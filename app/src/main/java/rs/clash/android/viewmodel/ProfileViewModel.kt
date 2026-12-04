package rs.clash.android.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import rs.clash.android.Global
import rs.clash.android.R
import rs.clash.android.data.AppData
import rs.clash.android.model.Profile
import rs.clash.android.model.ProfileListJson
import rs.clash.android.model.ProfileType
import rs.clash.android.ui.snackbar.SnackbarController
import uniffi.clash_android_ffi.DownloadProgress
import uniffi.clash_android_ffi.DownloadProgressCallback
import uniffi.clash_android_ffi.EyreException
import uniffi.clash_android_ffi.SubscriptionUpdate
import uniffi.clash_android_ffi.formatEyreError
import uniffi.clash_android_ffi.updateSubscription
import uniffi.clash_android_ffi.verifyConfig
import java.io.File

internal sealed interface ProfileDownload {
	data object Idle : ProfileDownload

	class Running : ProfileDownload {
		var progress by mutableStateOf<DownloadProgress?>(null)
	}

	data class Succeeded(
		val profileId: String?,
	) : ProfileDownload

	data object Failed : ProfileDownload
}

private class InvalidProfile(
	message: String,
) : Exception(message)

sealed interface Verification {
	data object Idle : Verification

	data object Checking : Verification

	sealed interface Result : Verification {
		data object MissingProfile : Result

		data class Valid(
			val detail: String,
		) : Result

		data class Invalid(
			val detail: String,
		) : Result
	}
}

class ProfileViewModel(
	application: Application,
) : AndroidViewModel(application) {
	companion object {
		// Download jobs can outlive their screen. Accessed on the UI thread.
		private var activeDownloads = 0
		internal val hasActiveDownloads: Boolean get() = activeDownloads > 0
	}

	val vpnSession = AppData.vpn.session

	private val prefs = Global.application.getSharedPreferences("file_prefs", Context.MODE_PRIVATE)
	private var savedFilePath: String? = null
	private var verifyJob: Job? = null
	var verification by mutableStateOf<Verification>(Verification.Idle)
		private set

	// Multiple profiles support
	val profiles = mutableStateListOf<Profile>()
	internal val transfer = ProfileTransfer(application, viewModelScope, ::importReceivedProfile)

	private suspend fun importReceivedProfile(
		source: File,
		offeredName: String,
		url: String?,
	): String {
		// The sender controls the display name. Give every received file a private path.
		val directory = File(getApplication<Application>().filesDir, "received-profiles")
		check(directory.isDirectory || directory.mkdir())
		val file = File.createTempFile("profile-", ".yaml", directory)
		var imported = false
		try {
			withContext(Dispatchers.IO) {
				source.inputStream().use { input -> file.outputStream().use { input.copyTo(it) } }
				verifyConfig(file.absolutePath)
			}
			val base = sanitizeProfileFileName(offeredName.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.'))
			val names = profiles.mapTo(mutableSetOf()) { it.name }
			val name = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base ($it)" }.first { it !in names }
			val profile =
				Profile(
					name = name,
					filePath = file.absolutePath,
					fileSize = file.length(),
					type = if (url == null) ProfileType.LOCAL else ProfileType.REMOTE,
					url = url,
				)
			addProfile(profile, activateFirst = savedFilePath == null)
			imported = true
			return name
		} finally {
			if (!imported) file.delete()
		}
	}

	val activeProfile: Profile? get() = profiles.firstOrNull { it.isActive }

	fun displayName(
		context: Context,
		uri: Uri,
	): String =
		context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
			val column = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
			if (column >= 0 && it.moveToFirst()) it.getString(column) else null
		} ?: "config.yaml"

	init {
		savedFilePath = prefs.getString("profile_path", null)
		// Load profiles list
		loadProfiles()
	}

	private fun loadProfiles() {
		val stored = prefs.getString("profiles_list", null)
		val loaded =
			try {
				stored?.let(ProfileListJson::decode).orEmpty()
			} catch (_: SerializationException) {
				// Decoder errors can contain subscription URLs from the stored JSON.
				Log.w("ProfileViewModel", "Could not read saved profile list")
				return
			}
		profiles.clear()
		profiles.addAll(loaded)
	}

	private fun saveProfiles(
		activePath: String? = savedFilePath,
		list: List<Profile> = profiles,
	) {
		prefs.edit {
			putString("profiles_list", ProfileListJson.encode(list))
			putString("profile_path", activePath)
		}
		savedFilePath = activePath
	}

	private fun addProfile(
		profile: Profile,
		activateFirst: Boolean = true,
	) {
		val entry = profile.copy(isActive = profiles.isEmpty() && activateFirst)
		val activePath = if (entry.isActive) entry.filePath else savedFilePath
		saveProfiles(activePath, profiles + entry)
		profiles.add(entry)
	}

	private inline fun <T> withNewProfileFile(
		context: Context,
		block: (File) -> T,
	): T {
		val file = File.createTempFile("profile-", ".yaml", context.filesDir)
		try {
			return block(file)
		} catch (failure: Throwable) {
			file.delete()
			throw failure
		}
	}

	fun saveFileToAppDirectory(
		context: Context,
		uri: Uri,
		profileName: String,
	): String? =
		try {
			withNewProfileFile(context) { file ->
				val size =
					checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
						file.outputStream().use { output -> input.copyTo(output) }
					}
				addProfile(Profile(name = sanitizeProfileFileName(profileName), filePath = file.path, fileSize = size))
				SnackbarController.showMessage(context.getString(R.string.profile_import_success))
				file.path
			}
		} catch (e: Exception) {
			SnackbarController.showMessage(context.getString(R.string.profile_import_failed, e.message ?: e.toString()))
			null
		}

	/**
	 * Turns an arbitrary user supplied profile name into a plain file name inside the
	 * app's files directory: path separators and traversal segments are replaced, and
	 * an empty result falls back to a generated name.
	 */
	private fun sanitizeProfileFileName(rawName: String): String {
		val sanitized =
			rawName
				.trim()
				.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_")
				.trim('.', ' ')
				.take(64)
		return if (sanitized.isEmpty() || sanitized == "..") {
			"profile_${System.currentTimeMillis()}"
		} else {
			sanitized
		}
	}

	fun activateProfile(
		context: Context,
		profile: Profile,
	) {
		val selected = profiles.firstOrNull { it.id == profile.id } ?: return
		if (selected.isActive) return

		for (index in profiles.indices) {
			val entry = profiles[index]
			val active = entry.id == selected.id
			if (entry.isActive != active) profiles[index] = entry.copy(isActive = active)
		}
		clearVerificationResult()
		saveProfiles(activePath = selected.filePath)

		viewModelScope.launch {
			val message = restartVpnForConfigChange(context) ?: context.getString(R.string.profile_activate_success, selected.name)
			if (activeProfile?.id == selected.id) SnackbarController.showMessage(message)
		}
	}

	fun deleteProfile(
		context: Context,
		profile: Profile,
	) {
		val removed = profiles.firstOrNull { it.id == profile.id } ?: return
		profiles.remove(removed)
		when {
			profiles.isEmpty() -> {
				clearVerificationResult()
				saveProfiles(activePath = null)
			}
			removed.isActive -> activateProfile(context, profiles.first())
			else -> saveProfiles()
		}
		// Legacy imports can share a path. Only the last entry owns deletion.
		if (profiles.none { it.filePath == removed.filePath }) File(removed.filePath).delete()
		SnackbarController.showMessage(
			getApplication<Application>().getString(R.string.profile_deleted, profile.name),
		)
	}

	fun renameProfile(
		context: Context,
		profile: Profile,
		newName: String,
	) {
		val index = profiles.indexOfFirst { it.id == profile.id }
		if (index >= 0) {
			profiles[index] = profiles[index].copy(name = newName)
			saveProfiles()
			SnackbarController.showMessage(
				getApplication<Application>().getString(R.string.profile_renamed),
			)
		}
	}

	fun verifyCurrentConfig() {
		if (verification == Verification.Checking) return
		val path = activeProfile?.filePath ?: savedFilePath
		verification = Verification.Checking
		verifyJob =
			viewModelScope.launch {
				val result =
					try {
						if (path == null) {
							Verification.Result.MissingProfile
						} else {
							Verification.Result.Valid(withContext(Dispatchers.IO) { verifyConfig(path) })
						}
					} catch (e: CancellationException) {
						throw e
					} catch (e: EyreException) {
						Verification.Result.Invalid(formatEyreError(e))
					} catch (e: Exception) {
						Verification.Result.Invalid(e.message ?: e.toString())
					}
				verification = result
			}
	}

	fun clearVerificationResult() {
		verifyJob?.cancel()
		verification = Verification.Idle
	}

	internal var download by mutableStateOf<ProfileDownload>(ProfileDownload.Idle)
		private set

	fun acknowledgeDownload() {
		if (download !is ProfileDownload.Running) download = ProfileDownload.Idle
	}

	private fun launchDownload(
		profileId: String?,
		failureMessage: Int,
		block: suspend (DownloadProgressCallback) -> String,
	) {
		if (download is ProfileDownload.Running) return
		val operation = ProfileDownload.Running()
		download = operation
		viewModelScope.launch {
			activeDownloads++
			try {
				val callback =
					object : DownloadProgressCallback {
						override fun onProgress(progress: DownloadProgress) {
							viewModelScope.launch(Dispatchers.Main.immediate) {
								if (download === operation) operation.progress = progress
							}
						}
					}
				val message = block(callback)
				download = ProfileDownload.Succeeded(profileId)
				SnackbarController.showMessage(message)
			} catch (e: CancellationException) {
				download = ProfileDownload.Idle
				throw e
			} catch (e: Exception) {
				download = ProfileDownload.Failed
				val message =
					when (e) {
						is InvalidProfile -> e.message.orEmpty()
						is EyreException -> getApplication<Application>().getString(failureMessage, formatEyreError(e))
						else -> getApplication<Application>().getString(failureMessage, e.message ?: e.toString())
					}
				SnackbarController.showMessage(message)
			} finally {
				activeDownloads--
			}
		}
	}

	fun addRemoteProfile(
		context: Context,
		profileName: String,
		url: String,
		autoUpdate: Boolean = false,
		userAgent: String? = null,
		proxyUrl: String? = null,
	) {
		launchDownload(null, R.string.profile_remote_add_failed) { progress ->
			withNewProfileFile(context) { file ->
				val result = updateSubscription(url, file.path, userAgent, proxyUrl ?: vpnSession.value.localProxyUrl, progress)
				val size =
					when (result) {
						is SubscriptionUpdate.Updated -> result.fileSize.toLong()
						is SubscriptionUpdate.InvalidConfig -> throw InvalidProfile(context.getString(R.string.profile_remote_verify_failed_removed))
					}
				addProfile(
					Profile(
						name = profileName,
						filePath = file.path,
						fileSize = size,
						type = ProfileType.REMOTE,
						url = url,
						lastUpdated = System.currentTimeMillis(),
						autoUpdate = autoUpdate,
						userAgent = userAgent,
						proxyUrl = proxyUrl,
					),
				)
			}
			context.getString(R.string.profile_remote_added)
		}
	}

	fun updateRemoteProfile(
		context: Context,
		profile: Profile,
		userAgent: String? = null,
		proxyUrl: String? = null,
	) {
		if (profile.type != ProfileType.REMOTE || profile.url == null) {
			SnackbarController.showMessage(context.getString(R.string.profile_update_remote_only))
			return
		}
		launchDownload(profile.id, R.string.profile_remote_update_failed) { progress ->
			val result =
				updateSubscription(
					profile.url,
					profile.filePath,
					userAgent ?: profile.userAgent,
					proxyUrl ?: profile.proxyUrl ?: vpnSession.value.localProxyUrl,
					progress,
				)
			val size =
				when (result) {
					is SubscriptionUpdate.Updated -> result.fileSize.toLong()
					is SubscriptionUpdate.InvalidConfig -> throw InvalidProfile(context.getString(R.string.profile_remote_verify_failed, result.detail))
				}
			val index = profiles.indexOfFirst { it.id == profile.id }
			if (index >= 0) {
				profiles[index] = profiles[index].copy(fileSize = size, lastUpdated = System.currentTimeMillis())
				saveProfiles()
			}
			context.getString(R.string.profile_config_updated)
		}
	}
}
