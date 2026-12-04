package rs.clash.traffictest

import android.app.Application
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal enum class Probe(
	val title: Int,
) {
	TCP(R.string.tcp),
	UDP(R.string.udp),
	DNS(R.string.dns),
	FAKE_IPV6(R.string.fake_ipv6),
}

internal sealed interface ProbeStatus {
	data object Running : ProbeStatus

	data class Complete(
		val passed: Boolean,
		val elapsed: Long,
		val detail: String,
	) : ProbeStatus
}

internal class ProbeViewModel(
	application: Application,
) : AndroidViewModel(application) {
	var host by mutableStateOf("10.0.2.2")
	var port by mutableStateOf("39007")
	var domain by mutableStateOf("example.com")
	var fakeIpRange6 by mutableStateOf("fdfe:dcba:9876::1/64")
	val results = mutableStateMapOf<Probe, ProbeStatus>()
	val running get() = ProbeStatus.Running in results.values

	fun run() {
		if (running) return
		val address = host.trim()
		val portText = port.trim()
		val dnsName = domain.trim()
		val prefix = fakeIpRange6.trim()
		val context = getApplication<Application>()
		for (probe in Probe.entries) results[probe] = ProbeStatus.Running
		for (probe in Probe.entries) {
			viewModelScope.launch {
				val start = SystemClock.elapsedRealtime()
				var passed = false
				val detail =
					try {
						val answer =
							withTimeoutOrNull(5_000) {
								when (probe) {
									Probe.TCP, Probe.UDP -> {
										val token = echo(address, portText, udp = probe == Probe.UDP)
										context.getString(R.string.verified_echo, token)
									}
									Probe.FAKE_IPV6 -> fakeIpV6Connect(dnsName, prefix).let { "${it.host} → [${it.address}]:443 · ${it.protocol}" }
									Probe.DNS -> dnsLookup(dnsName).mapNotNull { it.hostAddress }.distinct().joinToString("\n")
								}
							}
						passed = answer != null
						answer ?: context.getString(R.string.timeout)
					} catch (e: CancellationException) {
						throw e
					} catch (e: ProbeError) {
						context.getString(e.messageRes, *e.args)
					} catch (e: Exception) {
						val cause = e.cause ?: e
						cause.localizedMessage ?: cause.javaClass.simpleName
					}
				results[probe] = ProbeStatus.Complete(passed, SystemClock.elapsedRealtime() - start, detail)
			}
		}
	}
}
