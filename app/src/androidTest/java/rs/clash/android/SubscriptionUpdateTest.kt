package rs.clash.android

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import rs.clash.android.viewmodel.ProfileDownload
import rs.clash.android.viewmodel.ProfileViewModel
import uniffi.clash_android_ffi.EyreException
import uniffi.clash_android_ffi.SubscriptionUpdate
import uniffi.clash_android_ffi.formatEyreError
import uniffi.clash_android_ffi.updateSubscription
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket

@RunWith(AndroidJUnit4::class)
class SubscriptionUpdateTest {
	@get:Rule
	val folder = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

	private val original = "mixed-port: 7890\n".toByteArray()
	private val updated = "mixed-port: 7891\n".toByteArray()
	private lateinit var profile: File

	@Before
	fun createProfile() {
		profile = folder.newFile("profile.yaml")
		profile.writeBytes(original)
	}

	@Test
	fun failedImportCanRetryWithTheSameNameWithoutOverwritingThePreviousProfile() =
		runBlocking {
			val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as android.app.Application
			withContext(Dispatchers.Main) {
				val vm = ProfileViewModel(app)
				val previous = vm.profiles.map { it.id }.toSet()
				val name = "subscription-test-${System.nanoTime()}"
				try {
					val first = File(checkNotNull(vm.saveFileToAppDirectory(app, Uri.fromFile(profile), name)))

					suspend fun add(body: ByteArray) =
						serve(body) { url ->
							vm.addRemoteProfile(app, name, url)
							withTimeout(10_000) {
								while (vm.download is ProfileDownload.Running) delay(20)
								vm.download
							}
						}
					assertEquals(ProfileDownload.Failed, add("rules: [".toByteArray()))
					assertArrayEquals(original, first.readBytes())
					assertEquals(ProfileDownload.Succeeded(null), add(updated))
					val added = vm.profiles.filter { it.id !in previous }
					assertEquals(2, added.size)
					assertTrue(added[0].filePath != added[1].filePath)
					assertArrayEquals(original, first.readBytes())
					assertArrayEquals(updated, File(added[1].filePath).readBytes())
				} finally {
					vm.profiles
						.filter { it.id !in previous }
						.asReversed()
						.forEach { vm.deleteProfile(app, it) }
				}
			}
		}

	@Test
	fun completeValidDownloadReplacesProfile() =
		runBlocking {
			val result = download(updated)
			assertEquals(SubscriptionUpdate.Updated(updated.size.toULong()), result)
			assertProfile(updated)
		}

	@Test
	fun truncatedDownloadPreservesProfile() =
		runBlocking {
			val failure = runCatching { download(updated, contentLength = updated.size + 100) }.exceptionOrNull()
			assertNativeError(failure, "Failed to read download")
			assertProfile(original)
		}

	@Test
	fun httpErrorPreservesProfile() =
		runBlocking {
			val failure = runCatching { download(updated, status = "503 Service Unavailable") }.exceptionOrNull()
			assertNativeError(failure, "HTTP 503")
			assertProfile(original)
		}

	@Test
	fun invalidConfigPreservesProfile() =
		runBlocking {
			val result = download("rules: [".toByteArray())
			assertTrue(result is SubscriptionUpdate.InvalidConfig)
			assertProfile(original)
		}

	@Test
	fun failedReplacementPreservesProfile() =
		runBlocking {
			// A trailing slash on a regular file makes rename(2) fail after validation.
			val failure = runCatching { download(updated, destination = profile.path + "/") }.exceptionOrNull()
			assertNativeError(failure, "Failed to replace subscription")
			assertProfile(original)
		}

	private fun assertNativeError(
		failure: Throwable?,
		expected: String,
	) {
		assertTrue("Expected a native error, got $failure", failure is EyreException)
		val message = formatEyreError(failure as EyreException)
		assertTrue(message, expected in message)
	}

	private fun assertProfile(expected: ByteArray) {
		assertArrayEquals(expected, profile.readBytes())
		assertEquals(listOf(profile.name), folder.root.list()?.toList())
	}

	private suspend fun download(
		body: ByteArray,
		contentLength: Int = body.size,
		status: String = "200 OK",
		destination: String = profile.path,
	): SubscriptionUpdate = serve(body, contentLength, status) { url -> updateSubscription(url, destination, null, null, null) }

	private suspend fun <T> serve(
		body: ByteArray,
		contentLength: Int = body.size,
		status: String = "200 OK",
		request: suspend (String) -> T,
	): T =
		coroutineScope {
			ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
				server.soTimeout = 10_000
				val responder =
					async(Dispatchers.IO) {
						server.accept().use { socket ->
							socket.soTimeout = 10_000
							val reader = socket.getInputStream().bufferedReader()
							while (!reader.readLine().isNullOrEmpty()) {
								// Consume the request headers before replying.
							}
							val output = socket.getOutputStream()
							output.write("HTTP/1.1 $status\r\nContent-Length: $contentLength\r\nConnection: close\r\n\r\n".toByteArray())
							output.write(body)
						}
					}
				val result = request("http://127.0.0.1:${server.localPort}/config")
				responder.await()
				result
			}
		}
}
