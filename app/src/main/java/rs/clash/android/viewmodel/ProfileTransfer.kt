package rs.clash.android.viewmodel

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rs.clash.android.R
import rs.clash.android.model.Profile
import rs.clash.android.model.ProfileType
import uniffi.clash_android_ffi.EyreException
import uniffi.clash_android_ffi.Peer
import uniffi.clash_android_ffi.TransferEvent
import uniffi.clash_android_ffi.TransferException
import uniffi.clash_android_ffi.TransferSession
import uniffi.clash_android_ffi.openTransfer
import java.io.File
import java.net.Inet4Address

internal sealed interface TransferPhase {
	data object Opening : TransferPhase

	data object Discovering : TransferPhase

	data class Offered(
		val offer: TransferEvent.Offer,
	) : TransferPhase

	data class Receiving(
		val id: String,
	) : TransferPhase

	data object Finding : TransferPhase

	data object Sending : TransferPhase

	data object Finished : TransferPhase
}

internal data class TransferState(
	val profile: Profile?,
	val address: String = "",
	val peers: List<Peer> = emptyList(),
	val phase: TransferPhase = TransferPhase.Opening,
	val message: String = "",
) {
	val offer get() = (phase as? TransferPhase.Offered)?.offer
	val busy get() = phase is TransferPhase.Receiving || phase == TransferPhase.Finding || phase == TransferPhase.Sending
	val finished get() = phase == TransferPhase.Finished
}

internal class ProfileTransfer(
	private val app: Application,
	private val scope: CoroutineScope,
	private val importProfile: suspend (File, String, String?) -> String,
) {
	private val exclusive = Mutex()
	private var current by mutableStateOf<Run?>(null)
	val state: TransferState? get() = current?.state

	fun open(profile: Profile?) {
		close()
		current = Run(profile).also { it.start() }
	}

	fun close() {
		current?.stop()
		current = null
	}

	fun answer(accept: Boolean) {
		current?.answer(accept)
	}

	fun find(address: String) {
		current?.find(address)
	}

	fun send(
		peer: Peer,
		pin: String,
	) {
		current?.send(peer, pin)
	}

	private data class ActiveSession(
		val native: TransferSession,
		val scope: CoroutineScope,
	)

	private inner class Run(
		private val profile: Profile?,
	) {
		var state by mutableStateOf(TransferState(profile))
			private set
		private var job: Job? = null
		private var active: ActiveSession? = null
		private var receiveTimeout: Job? = null

		fun start() {
			job =
				scope.launch {
					try {
						exclusive.withLock { runSession() }
					} catch (e: CancellationException) {
						throw e
					} catch (e: Exception) {
						val message =
							when (e) {
								is EyreException -> R.string.lan_invalid
								is TransferException.Subscription -> R.string.lan_invalid_subscription
								else -> R.string.lan_failed
							}
						state = state.copy(phase = TransferPhase.Finished, message = app.getString(message))
					}
				}
		}

		fun stop() {
			job?.cancel()
			active?.native?.stop()
		}

		private suspend fun runSession() {
			val manager = app.getSystemService(ConnectivityManager::class.java)
			// Select the physical LAN even when the default network is a VPN.
			val network =
				manager.allNetworks.firstOrNull { network ->
					val caps = manager.getNetworkCapabilities(network) ?: return@firstOrNull false
					caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
						(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) &&
						manager.getLinkProperties(network)?.linkAddresses?.any { it.address is Inet4Address } == true
				} ?: throw IllegalStateException()
			val address = manager.getLinkProperties(network)!!.linkAddresses.first { it.address is Inet4Address }
			val host = requireNotNull(address.address.hostAddress)
			val lock =
				if (manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
					app.getSystemService(WifiManager::class.java).createMulticastLock("LocalSend")
				} else {
					null
				}
			val scratch = if (profile == null) File.createTempFile("localsend-", ".yaml", app.cacheDir) else null
			try {
				lock?.acquire()
				val native =
					withContext(NonCancellable) {
						openTransfer("Clash · ${Build.MODEL}", "$host/${address.prefixLength}", scratch?.absolutePath)
					}
				try {
					currentCoroutineContext().ensureActive()
					coroutineScope {
						active = ActiveSession(native, this)
						state = state.copy(phase = TransferPhase.Discovering, address = "$host:${native.port()}")
						launch { native.announce() }
						while (true) {
							when (val event = native.nextEvent()) {
								TransferEvent.PeersChanged -> state = state.copy(peers = native.peers().sortedBy { it.alias })
								is TransferEvent.Offer -> state = state.copy(phase = TransferPhase.Offered(event), message = "")
								is TransferEvent.Withdrawn ->
									if ((state.phase as? TransferPhase.Receiving)?.id == event.id || state.offer?.id == event.id) {
										receiveTimeout?.cancel()
										state = state.copy(phase = TransferPhase.Discovering, message = app.getString(R.string.lan_cancelled))
									}
								is TransferEvent.Received -> {
									receiveTimeout?.cancel()
									val name = importProfile(checkNotNull(scratch), event.name, event.url)
									val message = if (event.url == null) R.string.lan_imported else R.string.lan_imported_remote
									state = state.copy(phase = TransferPhase.Finished, message = app.getString(message, name))
									break
								}
							}
						}
					}
				} finally {
					active = null
					receiveTimeout?.cancel()
					native.stop()
					try {
						withContext(NonCancellable) { native.waitStopped() }
					} finally {
						native.close()
					}
				}
			} finally {
				if (lock?.isHeld == true) lock.release()
				scratch?.delete()
			}
		}

		fun answer(accept: Boolean) {
			val current = state
			val offer = current.offer ?: return
			val session = active ?: return
			session.native.answer(offer.id, accept)
			state = current.copy(phase = if (accept) TransferPhase.Receiving(offer.id) else TransferPhase.Discovering)
			if (accept) {
				receiveTimeout =
					session.scope.launch {
						delay(120_000)
						state = state.copy(phase = TransferPhase.Finished, message = app.getString(R.string.lan_failed))
						job?.cancel()
					}
			}
		}

		fun find(address: String) =
			action(TransferPhase.Finding) { native ->
				val parts = address.trim().split(':')
				require(parts.size <= 2)
				native.findPeer(parts.first(), parts.getOrNull(1)?.toUShort() ?: 53317u)
			}

		fun send(
			peer: Peer,
			pin: String,
		) = action(TransferPhase.Sending) { native ->
			val profile = checkNotNull(profile)
			val base =
				profile.name
					.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
					.take(120)
					.trim('.', ' ')
					.ifEmpty { "profile" }
			val filename = if (base.endsWith(".yaml", true) || base.endsWith(".yml", true)) base else "$base.yaml"
			val url = if (profile.type == ProfileType.REMOTE) profile.url.orEmpty() else null
			native.send(peer.fingerprint, profile.filePath, filename, pin.ifBlank { null }, url)
			state = state.copy(phase = TransferPhase.Finished, message = app.getString(R.string.lan_sent))
			job?.cancel()
		}

		private fun action(
			phase: TransferPhase,
			block: suspend (TransferSession) -> Unit,
		) {
			val session = active ?: return
			if (state.phase != TransferPhase.Discovering) return
			state = state.copy(phase = phase, message = "")
			session.scope.launch {
				try {
					block(session.native)
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					val reason =
						when (e) {
							is TransferException.Pin -> R.string.lan_pin_required
							is TransferException.Declined -> R.string.lan_declined
							is TransferException.File -> R.string.lan_size
							is TransferException.Subscription -> R.string.lan_invalid_subscription
							else -> R.string.lan_failed
						}
					state = state.copy(message = app.getString(reason))
				} finally {
					if (state.phase == phase) state = state.copy(phase = TransferPhase.Discovering)
				}
			}
		}
	}
}
