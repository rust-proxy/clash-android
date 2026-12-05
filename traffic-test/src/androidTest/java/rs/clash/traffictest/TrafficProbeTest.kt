package rs.clash.traffictest

import android.net.DnsResolver
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TrafficProbeTest {
	@Test
	fun probe() {
		val instrumentation = InstrumentationRegistry.getInstrumentation()
		val args = InstrumentationRegistry.getArguments()
		val port = args.getString("port", "39007")
		val domain = args.getString("domain", "example.com")
		val range = args.getString("range6", "fdfe:dcba:9876::1/64")
		val result = JSONObject()
		runBlocking {
			for ((family, host) in listOf("v4" to args.getString("v4", "10.0.2.2"), "v6" to args.getString("v6", "fec0::2"))) {
				val probes = JSONObject()
				for (protocol in listOf("tcp", "udp")) {
					probes.put(protocol, measure { echo(host, port, udp = protocol == "udp") })
				}
				result.put(family, probes)
			}
			result.put("dns", measure { JSONArray(dnsLookup(domain).mapNotNull { it.hostAddress }) })
			result.put(
				"fakeIpTls",
				measure {
					val tls = fakeIpV6Connect(domain, range)
					JSONObject().put("host", tls.host).put("address", tls.address).put("protocol", tls.protocol)
				},
			)
		}
		// Report data in progress; AndroidJUnitRunner sends the final test status.
		instrumentation.sendStatus(2, Bundle().apply { putString("probes", result.toString()) })
	}

	private suspend fun measure(probe: suspend () -> Any): JSONObject {
		val start = SystemClock.elapsedRealtime()
		val result = JSONObject()
		try {
			val value = withTimeoutOrNull(10_000) { probe() }
			if (value == null) result.put("error", "timeout") else result.put("value", value)
		} catch (e: CancellationException) {
			throw e
		} catch (e: ProbeError) {
			val context = InstrumentationRegistry.getInstrumentation().targetContext
			result.put("error", context.resources.getResourceEntryName(e.messageRes)).put("detail", context.getString(e.messageRes, *e.args))
		} catch (e: java.io.IOException) {
			result.put("error", e.javaClass.simpleName).put("detail", e.message)
		} catch (e: DnsResolver.DnsException) {
			result.put("error", e.javaClass.simpleName).put("detail", e.message).put("code", e.code)
		}
		return result.put("elapsedMs", SystemClock.elapsedRealtime() - start)
	}
}
