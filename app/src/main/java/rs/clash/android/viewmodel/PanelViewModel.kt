package rs.clash.android.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import rs.clash.android.R
import rs.clash.android.data.AppData
import rs.clash.android.data.ProxyInfo
import rs.clash.android.data.ProxyRepository
import rs.clash.android.service.VpnController
import rs.clash.android.service.coreReadyChanges

sealed interface ProxyDelay {
	data object Testing : ProxyDelay

	data object Timeout : ProxyDelay

	data class Measured(
		val millis: Int,
	) : ProxyDelay
}

enum class PanelLoad {
	Stopped,
	AwaitingFirstLoad,
	LoadingFirst,
	Loaded,
	Failed,
	Refreshing,
	;

	fun start() =
		when (this) {
			AwaitingFirstLoad -> LoadingFirst
			Loaded, Failed -> Refreshing
			else -> this
		}
}

data class PanelUiState(
	val proxies: List<ProxyInfo> = emptyList(),
	val delays: Map<String, ProxyDelay> = emptyMap(),
	val load: PanelLoad = PanelLoad.Stopped,
) {
	val isVpnRunning get() = load != PanelLoad.Stopped
	val hasLoaded get() = load == PanelLoad.Loaded || load == PanelLoad.Failed || load == PanelLoad.Refreshing
	val isRefreshing get() = load == PanelLoad.LoadingFirst || load == PanelLoad.Refreshing
	val isLoading get() = isRefreshing || load == PanelLoad.AwaitingFirstLoad
	val groups: List<ProxyInfo> get() = proxies.filter { it.all.isNotEmpty() }
	val proxyTypes: Map<String, String> get() = proxies.associate { it.name to it.proxyType }
}

sealed interface PanelAction {
	data object Refresh : PanelAction

	data class SelectProxy(
		val groupName: String,
		val proxyName: String,
	) : PanelAction

	data class TestGroupDelay(
		val groupName: String,
	) : PanelAction
}

data class PanelMessage(
	val resource: Int,
	val detail: String,
)

class PanelViewModel(
	private val repository: ProxyRepository = AppData.core,
	private val vpn: VpnController = AppData.vpn,
) : ViewModel() {
	private val state =
		MutableStateFlow(PanelUiState(load = if (vpn.session.value.coreReady) PanelLoad.AwaitingFirstLoad else PanelLoad.Stopped))
	val uiState = state.asStateFlow()
	private val actions = MutableSharedFlow<PanelAction>(extraBufferCapacity = 64)
	private val messages = Channel<PanelMessage>(Channel.BUFFERED)
	val effects = messages.receiveAsFlow()
	private val refreshMutex = Mutex()
	private val testing = mutableSetOf<String>()

	init {
		// Invalidate cached data across VPN sessions, even while this tab is hidden.
		// This observer does not perform controller requests.
		viewModelScope.launch {
			vpn.coreReadyChanges.collect { enabled ->
				updateRunningState(enabled)
			}
		}
	}

	private fun updateRunningState(enabled: Boolean) {
		state.update { current ->
			if (current.isVpnRunning == enabled) current else PanelUiState(load = if (enabled) PanelLoad.AwaitingFirstLoad else PanelLoad.Stopped)
		}
	}

	fun onAction(action: PanelAction) {
		actions.tryEmit(action)
	}

	/** Hidden/stopped pages have no action subscriber and cancel all outstanding work. */
	suspend fun observe() {
		vpn.coreReadyChanges.collectLatest { enabled ->
			updateRunningState(enabled)
			if (enabled) {
				coroutineScope {
					launch(start = CoroutineStart.UNDISPATCHED) {
						actions.collect { action -> launch { handleAction(action) } }
					}
					refreshProxies(retryOnFailure = !state.value.hasLoaded)
				}
			}
		}
	}

	private suspend fun handleAction(action: PanelAction) {
		when (action) {
			PanelAction.Refresh -> refreshProxies()
			is PanelAction.SelectProxy -> {
				refreshMutex.withLock {
					try {
						repository.selectProxy(action.groupName, action.proxyName)
						currentCoroutineContext().ensureActive()
						if (vpn.session.value.coreReady) loadProxies()
					} catch (e: CancellationException) {
						throw e
					} catch (e: Exception) {
						reportError(R.string.home_select_proxy_failed, e)
					}
				}
			}
			is PanelAction.TestGroupDelay -> {
				val proxies = state.value.proxies
				val group = proxies.firstOrNull { it.name == action.groupName } ?: return
				val leaves = proxies.filter { it.all.isEmpty() }.map { it.name }.toSet()
				coroutineScope {
					group.all
						.filter { it in leaves }
						.distinct()
						.map { name -> async { testDelay(name) } }
						.awaitAll()
				}
			}
		}
	}

	private suspend fun refreshProxies(retryOnFailure: Boolean = false) {
		refreshMutex.withLock { loadProxies(retryOnFailure) }
	}

	private suspend fun loadProxies(retryOnFailure: Boolean = false) {
		if (!vpn.session.value.coreReady) return
		val previous = state.value.load
		val loading = previous.start()
		state.update { it.copy(load = loading) }
		try {
			val proxies =
				try {
					repository.getProxies()
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					if (!retryOnFailure) throw e
					// The service can announce startup before its controller socket is ready.
					// A ready controller never pays this delay when returning to the tab.
					delay(1000)
					repository.getProxies()
				}
			currentCoroutineContext().ensureActive()
			if (!vpn.session.value.coreReady) return
			state.update { current ->
				val delays =
					proxies
						.mapNotNull { proxy ->
							val previous = current.delays[proxy.name]
							val measured = proxy.lastDelay?.takeIf { it > 0 }?.let(ProxyDelay::Measured)
							val value = if (previous == ProxyDelay.Testing) previous else measured ?: previous
							value?.let { proxy.name to it }
						}.toMap()
				current.copy(proxies = proxies, delays = delays, load = PanelLoad.Loaded)
			}
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			currentCoroutineContext().ensureActive()
			if (vpn.session.value.coreReady) state.update { it.copy(load = PanelLoad.Failed) }
			reportError(R.string.home_api_error, e)
		} finally {
			state.update { if (it.load == loading) it.copy(load = previous) else it }
		}
	}

	private suspend fun testDelay(name: String) {
		if (!testing.add(name)) return
		val previous = state.value.delays[name]
		try {
			state.update { it.copy(delays = it.delays + (name to ProxyDelay.Testing)) }
			val delay = repository.getProxyDelay(name)
			currentCoroutineContext().ensureActive()
			if (vpn.session.value.coreReady) state.update { it.copy(delays = it.delays + (name to ProxyDelay.Measured(delay))) }
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			currentCoroutineContext().ensureActive()
			if (vpn.session.value.coreReady) state.update { it.copy(delays = it.delays + (name to ProxyDelay.Timeout)) }
		} finally {
			testing.remove(name)
			state.update { current ->
				if (current.delays[name] == ProxyDelay.Testing) {
					val delays = if (previous == null) current.delays - name else current.delays + (name to previous)
					current.copy(delays = delays)
				} else {
					current
				}
			}
		}
	}

	private suspend fun reportError(
		resource: Int,
		error: Exception,
	) {
		currentCoroutineContext().ensureActive()
		if (vpn.session.value.coreReady) messages.send(PanelMessage(resource, error.message ?: error.toString()))
	}
}
