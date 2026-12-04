package rs.clash.android

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import rs.clash.android.model.Profile
import rs.clash.android.viewmodel.ProfileTransfer
import rs.clash.android.viewmodel.TransferPhase
import java.net.Inet4Address

@RunWith(AndroidJUnit4::class)
class ProfileTransferTest {
	@Test
	fun reopeningDuringCleanupReleasesTheListenerAndKeepsTheLastSession() =
		runBlocking {
			val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
			val manager = app.getSystemService(ConnectivityManager::class.java)
			assumeTrue(
				manager.allNetworks.any { network ->
					val caps = manager.getNetworkCapabilities(network)
					(
						caps?.hasTransport(
							NetworkCapabilities.TRANSPORT_WIFI,
						) == true ||
							caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
					) &&
						manager
							.getLinkProperties(network)
							?.linkAddresses
							.orEmpty()
							.any { it.address is Inet4Address }
				},
			)
			withContext(Dispatchers.Main) {
				val transfer = ProfileTransfer(app, this) { _, _, _ -> error("Unexpected import") }

				suspend fun listen() =
					withTimeout(15_000) {
						while (transfer.state?.phase == TransferPhase.Opening) delay(20)
						checkNotNull(transfer.state)
					}
				try {
					transfer.open(null)
					val first = listen()
					assertEquals(first.message, TransferPhase.Discovering, first.phase)
					val profile = Profile(name = "Sharing", filePath = "/unused.yaml")
					transfer.open(null)
					transfer.open(profile)
					val last = listen()
					assertEquals(last.message, TransferPhase.Discovering, last.phase)
					assertEquals(profile, last.profile)
					// An unrelated app can already own the default port on the device.
					if (first.address.endsWith(":53317")) assertEquals(first.address, last.address)
				} finally {
					transfer.close()
				}
				assertEquals(null, transfer.state)
			}
		}
}
