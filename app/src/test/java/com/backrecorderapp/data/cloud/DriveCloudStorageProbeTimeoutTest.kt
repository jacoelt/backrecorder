package com.backrecorderapp.data.cloud

import com.google.api.client.http.HttpResponseException
import com.google.api.client.http.LowLevelHttpRequest
import com.google.api.client.http.LowLevelHttpResponse
import com.google.api.client.json.gson.GsonFactory
import com.google.api.client.testing.http.MockHttpTransport
import com.google.api.client.testing.http.MockLowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpResponse
import com.google.api.services.drive.Drive
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The connect timeout applies per resolved address, so the client's 20s default is minutes on a
 * network that drops packets (#199). Runs the real Drive client, since the timeout only exists on
 * the request it builds.
 */
class DriveCloudStorageProbeTimeoutTest {

    private data class Sent(val url: String, val connectTimeoutMs: Int)

    private val sent = mutableListOf<Sent>()
    private var status = 200

    private val transport = object : MockHttpTransport() {
        override fun buildRequest(method: String, url: String): LowLevelHttpRequest =
            object : MockLowLevelHttpRequest(url) {
                private var connectTimeoutMs = 0

                override fun setTimeout(connectTimeout: Int, readTimeout: Int) {
                    connectTimeoutMs = connectTimeout
                }

                override fun execute(): LowLevelHttpResponse {
                    sent += Sent(url, connectTimeoutMs)
                    return MockLowLevelHttpResponse()
                        .setStatusCode(status)
                        .setContentType("application/json; charset=UTF-8")
                        .setContent("""{"files":[{"id":"some-id"}]}""")
                }
            }
    }

    private val storage = DriveCloudStorage(
        mockk {
            every { drive } returns Drive.Builder(
                transport,
                GsonFactory.getDefaultInstance(),
                null
            ).setApplicationName("test").build()
            every { grantGeneration } returns 1
        }
    )

    @Test
    fun `gives up on connecting sooner than the client's default when looking for a copy`() =
        runTest {
            assertEquals("some-id", storage.findSavedRecording("run-id"))

            val probe = sent.single { it.url.contains("uploadRunId") }
            assertEquals(10_000, probe.connectTimeoutMs)
        }

    @Test
    fun `asks Drive for nothing but an answer when checking it is reachable`() = runTest {
        storage.checkReachable()

        assertTrue(sent.single().url, sent.single().url.contains("/about"))
        assertEquals(10_000, sent.single().connectTimeoutMs)
    }

    @Test
    fun `surfaces an error answer from the reachability check`() = runTest {
        status = 503

        val failure = runCatching { storage.checkReachable() }.exceptionOrNull()

        assertEquals(503, (failure as HttpResponseException).statusCode)
    }
}
