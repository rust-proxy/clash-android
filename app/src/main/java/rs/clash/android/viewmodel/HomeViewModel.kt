package rs.clash.android.viewmodel

import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import rs.clash.android.R
import rs.clash.android.data.AppData
import rs.clash.android.data.Overview
import rs.clash.android.data.OverviewRepository
import rs.clash.android.service.VpnController
import rs.clash.android.service.VpnSessionState
import rs.clash.android.service.VpnStartResult
import rs.clash.android.service.coreReadyChanges

data class HomeUiState(
	val session: VpnSessionState = VpnSessionState.Stopped,
	private val snapshot: Overview? = null,
) {
	val isVpnRunning get() = session.running
	val overview get() = snapshot ?: Overview()
	val hasLoadedOverview get() = snapshot != null
}

sealed interface HomeAction {
	data object StartVpn : HomeAction

	data object RestartVpn : HomeAction

	data object StopVpn : HomeAction

	data class PermissionResult(
		val granted: Boolean,
	) : HomeAction
}

sealed interface HomeEffect {
	data class RequestVpnPermission(
		val intent: Intent,
	) : HomeEffect

	data class Message(
		val resource: Int,
		val detail: String? = null,
	) : HomeEffect
}

internal enum class VpnPermission { Start, Restart, Cancelled }

class HomeViewModel(
	private val overviewRepository: OverviewRepository,
	private val vpn: VpnController,
	private val savedState: SavedStateHandle = SavedStateHandle(),
) : ViewModel() {
	constructor(savedState: SavedStateHandle) : this(AppData.core, AppData.vpn, savedState)

	private val state = MutableStateFlow(HomeUiState(session = vpn.session.value))
	val uiState = state.asStateFlow()
	private val effectChannel = Channel<HomeEffect>(Channel.BUFFERED)
	private var pendingPermission: VpnPermission?
		get() = savedState["vpn-permission"]
		set(value) {
			savedState["vpn-permission"] = value
		}
	val effects = effectChannel.receiveAsFlow()

	init {
		// Keep service state current while hidden without polling the controller.
		viewModelScope.launch {
			vpn.session.collect { session ->
				state.update { current ->
					if (session.coreReady) current.copy(session = session) else HomeUiState(session = session)
				}
			}
		}
	}

	fun onAction(action: HomeAction) {
		when (action) {
			HomeAction.StartVpn -> if (pendingPermission == null) startVpn()
			HomeAction.RestartVpn -> if (pendingPermission == null) startVpn(restart = true)
			HomeAction.StopVpn -> {
				if (pendingPermission != null) pendingPermission = VpnPermission.Cancelled
				vpn.stop()
			}
			is HomeAction.PermissionResult -> {
				val pending = pendingPermission
				pendingPermission = null
				if (action.granted && pending != VpnPermission.Cancelled) startVpn(pending == VpnPermission.Restart && vpn.session.value.running)
			}
		}
	}

	private fun startVpn(restart: Boolean = false) {
		if (restart) {
			viewModelScope.launch {
				try {
					handleStartResult(vpn.restart(), restart = true)
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					effectChannel.send(HomeEffect.Message(R.string.home_restart_failed, e.localizedMessage ?: e.toString()))
				}
			}
		} else {
			handleStartResult(vpn.start(), restart = false)
		}
	}

	private fun handleStartResult(
		result: VpnStartResult,
		restart: Boolean,
	) {
		when (result) {
			VpnStartResult.Started -> Unit
			VpnStartResult.MissingProfile -> effectChannel.trySend(HomeEffect.Message(R.string.home_select_profile_first))
			is VpnStartResult.PermissionRequired -> {
				pendingPermission = if (restart) VpnPermission.Restart else VpnPermission.Start
				effectChannel.trySend(HomeEffect.RequestVpnPermission(result.intent))
			}
		}
	}

	/** The resumed destination owns this collection, including in-flight FFI requests. */
	suspend fun observe() {
		pollWhileServiceRunning(
			vpn.coreReadyChanges,
			intervalMillis = 3000,
			initialDelayMillis = { if (state.value.hasLoadedOverview) 0L else 1000L },
			refresh = ::refreshOverview,
		)
	}

	private suspend fun refreshOverview() {
		try {
			val overview = overviewRepository.getOverview()
			currentCoroutineContext().ensureActive()
			val session = vpn.session.value
			if (session.coreReady) state.value = HomeUiState(session, snapshot = overview)
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			currentCoroutineContext().ensureActive()
			if (vpn.session.value.coreReady) {
				effectChannel.send(HomeEffect.Message(R.string.home_stats_error, e.message ?: e.toString()))
			}
		}
	}
}
