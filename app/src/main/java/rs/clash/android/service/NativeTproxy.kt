package rs.clash.android.service

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import rs.clash.android.R
import rs.clash.android.ui.snackbar.SnackbarController
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile

internal val ApplicationInfo.installedApks: List<String>
	get() = listOf(sourceDir) + splitSourceDirs.orEmpty()

/** Select the same ABI for the module launcher and the library it loads. */
internal fun findTproxyCore(apks: List<String>): Pair<String, String> {
	val abis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
	return apks.firstNotNullOfOrNull { path ->
		ZipFile(path).use { zip ->
			abis.firstOrNull { zip.getEntry("lib/$it/libclash_android_ffi.so") != null }?.let { path to it }
		}
	} ?: throw IOException("No compatible TPROXY core in installed APKs")
}

internal data class NativeStatus(
	val pid: Int,
	val ownerUid: Int,
	val session: VpnSessionState,
	val tcpDnsBackend: String?,
) {
	val ready get() = session.coreReady
}

internal object TproxySocket {
	const val PORT = 17893
	const val TCP_DNS_PORT = 17894

	fun request(
		path: String,
		uid: Int,
		command: Char = '?',
	): NativeStatus? {
		LocalSocket().use { socket ->
			try {
				socket.connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
			} catch (_: IOException) {
				return null
			}
			socket.soTimeout = 6500
			val peer = socket.peerCredentials
			// An App update can still find a legacy AID_NOBODY session to stop.
			check((peer.uid == 0 || peer.uid == 9999) && peer.gid == uid) { "Unexpected TPROXY socket owner" }
			socket.outputStream.write(command.code)
			val reply = socket.inputStream.bufferedReader().readLine() ?: error("Core disconnected")
			if (reply == "STOPPED") return null
			val fields = reply.split(' ')
			val (phase, port) = fields
			val mixedPort = port.toInt().takeIf { it > 0 }
			val session =
				when (phase) {
					"STARTING" -> VpnSessionState.Starting(mixedPort)
					"READY" -> VpnSessionState.Ready(mixedPort)
					else -> error("Unknown TPROXY state")
				}
			return NativeStatus(peer.pid, peer.uid, session, fields.getOrNull(2))
		}
	}
}

internal enum class TproxyAction(
	val wire: String,
) {
	Start("start"),
	Restart("restart"),
	Stop("stop"),
	Recover("recover"),
}

private enum class NativeRequest { Idle, Requested, Changing }

/** The app holds a connection only while making a request. Closing the UI cannot stop the core. */
internal class NativeTproxy(
	private val context: Context,
	private val scope: CoroutineScope,
) {
	companion object {
		const val MODE_KEY = "kernel_su_tproxy"
		const val DNS_KEY = "tproxy_system_dns"
		private const val REQUESTED = "native_tproxy_requested"
		private const val IN_FLIGHT = "native_tproxy_changing"
	}

	private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
	private val control = File(context.noBackupFilesDir, "tproxy.sock").path
	private val serial = Mutex()
	private val request: NativeRequest get() =
		when {
			!prefs.getBoolean(REQUESTED, false) -> NativeRequest.Idle
			prefs.getBoolean(IN_FLIGHT, false) -> NativeRequest.Changing
			else -> NativeRequest.Requested
		}

	private fun recordRequest(state: NativeRequest) {
		val editor = prefs.edit().putBoolean(REQUESTED, state != NativeRequest.Idle)
		if (state == NativeRequest.Changing) {
			check(editor.putBoolean(IN_FLIGHT, true).commit())
		} else {
			editor.remove(IN_FLIGHT).apply()
		}
	}

	private val snapshot =
		MutableStateFlow<VpnSessionState>(
			when (request) {
				NativeRequest.Idle -> VpnSessionState.Stopped
				NativeRequest.Changing, NativeRequest.Requested -> VpnSessionState.Starting()
			},
		)
	val state = snapshot.asStateFlow()
	private var observers = 0
	private var monitor: Job? = null

	fun attach() {
		if (++observers != 1) return
		monitor =
			scope.launch {
				var recover = true
				while (isActive) {
					if (prefs.getBoolean(MODE_KEY, false) || request != NativeRequest.Idle) {
						serial.withLock {
							try {
								var status = query()
								report(status)
								if (status?.ready == true && request != NativeRequest.Changing) {
									recover = true
								} else if (recover && request != NativeRequest.Idle) {
									// Reconcile interrupted rule transactions once per attach or lost core.
									recover = false
									withContext(Dispatchers.IO) { manage(TproxyAction.Recover, JSONObject()) }
									status = query()
									recordRequest(if (status == null) NativeRequest.Idle else NativeRequest.Requested)
									report(status)
								}
							} catch (e: CancellationException) {
								throw e
							} catch (e: Exception) {
								Log.w("ClashTproxy", "Could not reconcile native session", e)
							}
						}
					}
					delay(2000)
				}
			}
	}

	fun detach() {
		if (--observers == 0) monitor?.cancel()
	}

	private suspend fun query() = withContext(Dispatchers.IO) { TproxySocket.request(control, Process.myUid()) }

	private fun report(status: NativeStatus?) {
		snapshot.value = status?.session ?: VpnSessionState.Stopped
	}

	suspend fun change(
		action: TproxyAction,
		config: JSONObject = JSONObject(),
	) = serial.withLock {
		try {
			if (action != TproxyAction.Stop) {
				snapshot.value = VpnSessionState.Starting()
			}
			withContext(Dispatchers.IO) {
				recordRequest(NativeRequest.Changing)
				manage(action, config)
			}
			val status = query()
			check(if (action == TproxyAction.Stop) status == null else status?.ready == true)
			recordRequest(if (status == null) NativeRequest.Idle else NativeRequest.Requested)
			report(status)
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			report(query())
			Log.e("ClashTproxy", "Native session operation failed", e)
			throw e
		}
	}

	fun enqueue(
		action: TproxyAction,
		config: JSONObject = JSONObject(),
	) {
		scope.launch {
			try {
				change(action, config)
			} catch (e: CancellationException) {
				throw e
			} catch (_: Exception) {
				SnackbarController.showMessage(context.getString(R.string.tproxy_failed))
			}
		}
	}

	private fun manage(
		action: TproxyAction,
		config: JSONObject,
	) {
		val info = context.applicationInfo
		val apks = info.installedApks
		val (apk, abi) = findTproxyCore(apks)
		val library =
			File(info.nativeLibraryDir, "libclash_android_ffi.so").takeIf { it.isFile }?.path
				?: "$apk!/lib/$abi/libclash_android_ffi.so"
		val runtime = "/system/bin/app_process" + if (Process.is64Bit()) "64" else "32"

		fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"
		val uid = Process.myUid()
		val args =
			listOf(
				runtime,
				"/system/bin",
				"--nice-name=clash-tproxy-control",
				TproxyManager::class.java.name,
				action.wire,
				uid.toString(),
				abi,
				library,
				control,
			)
		val command = "export CLASSPATH=${quote(apks.joinToString(":"))}; exec " + args.joinToString(" ", transform = ::quote)
		val profile = File(context.noBackupFilesDir, "tproxy-profile.yaml")
		try {
			if (action == TproxyAction.Start || action == TproxyAction.Restart) {
				prepareSession(config, profile, uid)
			}
			val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
			try {
				process.outputStream.bufferedWriter().use { it.write(config.toString()) }
				process.inputStream.bufferedReader().useLines { lines -> lines.forEach { _ -> } }
				check(process.waitFor() == 0) { "KernelSU $action failed" }
			} finally {
				process.destroy()
			}
		} finally {
			profile.delete()
		}
	}

	private fun prepareSession(
		config: JSONObject,
		profile: File,
		uid: Int,
	) {
		// Only this app and its native session have the app GID. Permit
		// traversal to the shared sockets without exposing private files.
		val data = File(context.applicationInfo.dataDir)
		val stat = Os.stat(data.path)
		check(stat.st_gid == uid)
		Os.chmod(data.path, (stat.st_mode and 4095) or OsConstants.S_IXGRP)
		for (dir in listOf(context.noBackupFilesDir, context.cacheDir)) {
			val metadata = Os.stat(dir.path)
			check(metadata.st_gid == uid || metadata.st_gid == uid + 10000)
			Os.chmod(dir.path, (metadata.st_mode and 4095) or OsConstants.S_IRWXG)
		}
		// Older VPN sessions created this shared selection cache as 0644.
		val cache = File(context.cacheDir, "cache.db")
		if (cache.isFile) {
			val metadata = Os.lstat(cache.path)
			if (metadata.st_uid == uid && OsConstants.S_ISREG(metadata.st_mode)) {
				Os.chmod(cache.path, (metadata.st_mode and 4095) or OsConstants.S_IRGRP or OsConstants.S_IWGRP)
			}
		}
		File(config.getString("path")).inputStream().use { copyForCore(it, profile) }
		config.put("path", profile.path)
		for (name in listOf("Country.mmdb", "geosite.dat")) {
			context.assets.open("clash-res/$name").use { copyForCore(it, File(context.cacheDir, name)) }
		}
		config
			.put("workDir", context.cacheDir.path)
			.put("control", control)
			.put("tproxyPort", TproxySocket.PORT)
			.put("tcpDnsPort", TproxySocket.TCP_DNS_PORT.takeIf { config.getBoolean("systemDns") })
	}

	private fun copyForCore(
		input: InputStream,
		dest: File,
	) {
		val temp = File.createTempFile("clash-asset", null, dest.parentFile)
		try {
			temp.outputStream().use { input.copyTo(it) }
			Os.chmod(temp.path, 416) // 0640, readable by the app-specific group.
			check(temp.renameTo(dest))
		} finally {
			temp.delete()
		}
	}
}
