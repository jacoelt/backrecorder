package com.backrecorderapp.data.cloud

import com.backrecorderapp.diagnostics.NoOpCrashReporter

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.backrecorderapp.data.billing.BillingRepository
import com.backrecorderapp.data.billing.SubscriptionStatus
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.CloudUploadMode
import com.backrecorderapp.domain.SubscriptionGate
import com.backrecorderapp.domain.testSubscriptionGate
import com.google.api.client.http.HttpHeaders
import com.google.api.client.http.HttpResponseException
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * The saved-recording Drive copy (issue #84).
 *
 * Three properties matter more than the happy path and are what most of these pin: the upload
 * never runs for someone who is not entitled to it or who turned uploads off; a file handed over
 * is always cleaned up afterwards - success, refusal or exhausted retries alike - because the
 * caller has already let go of it; and a failure the user *was* entitled to is always reported,
 * including the second of two identical ones, which a conflating `StateFlow` used to swallow.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SavedRecordingUploaderTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var capabilities: NetworkCapabilities
    private lateinit var uploadFailureNotifier: UploadFailureNotifier
    private lateinit var driveCloudStorage: DriveCloudStorage
    private lateinit var driveAuthManager: DriveAuthManager
    private lateinit var isAuthorized: MutableStateFlow<Boolean>
    private lateinit var appPreferences: AppPreferences
    private lateinit var billingRepository: BillingRepository
    private lateinit var subscriptionGate: SubscriptionGate
    private lateinit var statusResolved: MutableStateFlow<Boolean>

    @Before
    fun setup() {
        mockkStatic(Log::class)
        every { Log.d(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0
        every { Log.e(any(), any()) } returns 0

        context = mockk(relaxed = true)
        every { context.cacheDir } returns temporaryFolder.root
        every { context.getString(any(), *anyVararg()) } answers {
            "upload of ${secondArg<Array<Any>>().firstOrNull()} failed"
        }

        connectivityManager = mockk()
        capabilities = mockk()
        uploadFailureNotifier = mockk(relaxed = true)
        every { context.getSystemService(ConnectivityManager::class.java) } returns
            connectivityManager
        every { connectivityManager.activeNetwork } returns mockk()
        every { connectivityManager.getNetworkCapabilities(any()) } returns capabilities
        every { capabilities.hasTransport(any()) } returns true
        every { capabilities.hasCapability(any()) } returns true

        driveCloudStorage = mockk(relaxed = true)
        every { driveCloudStorage.isInitialized } returns true
        // Explicit because a relaxed mock answers a String? with "", which the uploader would
        // read as a copy a previous attempt had landed and every retry test would stop at one.
        coEvery { driveCloudStorage.findSavedRecording(any()) } returns null

        driveAuthManager = mockk(relaxed = true)
        isAuthorized = MutableStateFlow(true)
        every { driveAuthManager.isAuthorized } returns isAuthorized

        appPreferences = mockk(relaxed = true)
        every { appPreferences.cloudUploadMode } returns flowOf(CloudUploadMode.WIFI_ONLY)

        billingRepository = mockk(relaxed = true)
        statusResolved = MutableStateFlow(true)
        every { billingRepository.statusResolved } returns statusResolved
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.ACTIVE
        subscriptionGate = testSubscriptionGate(billingRepository)
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    private fun buildUploader(scope: CoroutineScope) = SavedRecordingUploader(
        context,
        driveCloudStorage,
        driveAuthManager,
        appPreferences,
        subscriptionGate,
        uploadFailureNotifier,
        NoOpCrashReporter,
        scope
    )

    /**
     * Runs [body] with a live collector on [SavedRecordingUploader.uploadFailures] and hands back
     * everything it reported. The collector is started first and drained at the end because the
     * channel's delivery is itself under test — reading the flow only afterwards would hide an
     * ordering or buffering bug.
     */
    private fun TestScope.withFailureCollector(
        uploader: SavedRecordingUploader,
        body: () -> Unit
    ): List<String> {
        val reported = mutableListOf<String>()
        val collector = launch { uploader.uploadFailures.collect { reported += it } }
        advanceUntilIdle()

        body()
        advanceUntilIdle()

        collector.cancel()
        return reported
    }

    /** A finished recording, in a directory the uploader does not own. */
    private fun sourceFile(name: String = "My Recording.m4a"): File {
        val dir = File(temporaryFolder.root, "source").apply { mkdirs() }
        return File(dir, name).apply { writeBytes(RECORDING_BYTES) }
    }

    private fun stagingDir() = File(temporaryFolder.root, "saved_uploads")

    private fun httpError(status: Int, body: String) =
        HttpResponseException.Builder(status, "failed", HttpHeaders())
            .setContent(body)
            .build()

    @Test
    fun `uploads a saved recording to the Drive root under the name the user chose`() = runTest {
        // Asserted inside the stub: the staged copy must still exist, with the recording's bytes,
        // at the moment Drive reads it — the whole point of taking the file over by rename.
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
            val staged = firstArg<File>()
            assertTrue("the staged file must exist during the upload", staged.exists())
            assertTrue(
                "the staged file must hold the recording's bytes",
                staged.readBytes().contentEquals(RECORDING_BYTES)
            )
            "drive-id"
        }
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = 1) {
            driveCloudStorage.uploadSavedRecording(any(), "My Recording.m4a", any())
        }
        assertTrue("a successful upload must report nothing", reported.isEmpty())
    }

    @Test
    fun `does not upload when the user turned cloud uploads off`() = runTest {
        every { appPreferences.cloudUploadMode } returns flowOf(CloudUploadMode.OFF)
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = 0) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        assertTrue("a refusal must be silent", reported.isEmpty())
    }

    @Test
    fun `does not upload for a free user`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.FREE
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = 0) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        // A refusal is not a failure: the user was never entitled to the copy, so nothing is said.
        assertTrue(reported.isEmpty())
    }

    /**
     * An upload mode other than OFF does not imply a connected account: settings writes the mode
     * before asking for consent and leaves it set if the user backs out. Reporting that state
     * would put a failure notification on every save, forever, for a copy they never granted
     * access for — so it stays silent.
     */
    @Test
    fun `says nothing when Drive was never connected`() = runTest {
        isAuthorized.value = false
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = 0) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        assertTrue("no grant means nothing was promised", reported.isEmpty())
    }

    /**
     * The grant is restored asynchronously at launch. A connected user who saves in that window
     * must not be read as having no grant and lose the copy with nothing to retry it.
     */
    @Test
    fun `waits for a grant still being restored at launch`() = runTest {
        isAuthorized.value = false
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } returns "drive-id"
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        uploader.enqueue(sourceFile(), "My Recording.m4a")
        advanceTimeBy(5_000)
        coVerify(exactly = 0) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }

        isAuthorized.value = true
        advanceUntilIdle()

        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
    }

    @Test
    fun `does not upload over cellular when the user chose Wi-Fi only, and says so`() = runTest {
        every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns false
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = 0) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        assertEquals(1, reported.size)
    }

    /** Silent to the user, but not to a release build's logs: nobody chose this decline (#107). */
    @Test
    fun `leaves a release-visible log line when no grant blocks the copy`() = runTest {
        isAuthorized.value = false
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        withFailureCollector(uploader) { uploader.enqueue(sourceFile(), "My Recording.m4a") }

        verify(exactly = 1) { Log.w(any(), match<String> { it.contains("No Drive grant") }) }
    }

    @Test
    fun `leaves a release-visible log line when billing never answers`() = runTest {
        statusResolved.value = false
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        withFailureCollector(uploader) { uploader.enqueue(sourceFile(), "My Recording.m4a") }

        verify(exactly = 1) { Log.w(any(), match<String> { it.contains("never resolved") }) }
    }

    @Test
    fun `logs nothing when the user turned uploads off`() = runTest {
        every { appPreferences.cloudUploadMode } returns flowOf(CloudUploadMode.OFF)
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        withFailureCollector(uploader) { uploader.enqueue(sourceFile(), "My Recording.m4a") }

        assertDeclinedWithoutLogging()
    }

    @Test
    fun `logs nothing for a user who is not entitled`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.FREE
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        withFailureCollector(uploader) { uploader.enqueue(sourceFile(), "My Recording.m4a") }

        assertDeclinedWithoutLogging()
    }

    /** Staged and then dropped proves the decline path ran, so the silence is not vacuous. */
    private fun assertDeclinedWithoutLogging() {
        coVerify(exactly = 0) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        assertTrue(stagingDir().listFiles().orEmpty().isEmpty())
        verify(exactly = 0) { Log.w(any(), any<String>()) }
        verify(exactly = 0) { Log.w(any(), any<String>(), any()) }
    }

    @Test
    fun `waits for billing to answer rather than refusing a subscriber Play was slow about`() =
        runTest {
            statusResolved.value = false
            coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } returns "drive-id"
            val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

            uploader.enqueue(sourceFile(), "My Recording.m4a")
            advanceTimeBy(5_000)
            coVerify(exactly = 0) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }

            statusResolved.value = true
            advanceUntilIdle()

            coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        }

    @Test
    fun `gives up silently when billing never answers`() = runTest {
        statusResolved.value = false
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = 0) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        // Entitlement was never established, so this is a refusal rather than a failure.
        assertTrue(reported.isEmpty())
        assertTrue("no staged file may survive", stagingDir().listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `retries a failing upload and reports nothing once one attempt succeeds`() = runTest {
        var attempts = 0
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
            attempts++
            if (attempts < 2) throw RuntimeException("transient") else "drive-id"
        }
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        assertEquals(2, attempts)
        assertTrue(reported.isEmpty())
        verify(exactly = 0) { uploadFailureNotifier.notifyUploadFailed(any()) }
    }

    @Test
    fun `gives up after three attempts and reports the failure in app and as a notification`() =
        runTest {
            coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws
                RuntimeException("Drive is down")
            val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
            val reported = withFailureCollector(uploader) {
                uploader.enqueue(sourceFile(), "My Recording.m4a")
            }

            coVerify(exactly = SavedRecordingUploader.MAX_ATTEMPTS) {
                driveCloudStorage.uploadSavedRecording(any(), any(), any())
            }
            assertEquals(1, reported.size)
            verify(exactly = 1) { uploadFailureNotifier.notifyUploadFailed(any()) }
        }

    @Test
    fun `reports a Drive refusal that comes back as no file id`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } returns null
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = SavedRecordingUploader.MAX_ATTEMPTS) {
            driveCloudStorage.uploadSavedRecording(any(), any(), any())
        }
        assertEquals(1, reported.size)
    }

    /**
     * The regression this suite exists for. Two saves of the same selection produce the same
     * display name, so both failures carry identical text; a conflating `StateFlow` dropped the
     * second and the user was told about one of two lost backups.
     */
    @Test
    fun `reports both failures when two uploads of the same name fail`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws
            RuntimeException("Drive is down")
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile("a.m4a"), "My Recording.m4a")
            uploader.enqueue(sourceFile("b.m4a"), "My Recording.m4a")
        }

        assertEquals("both failures must reach the user", 2, reported.size)
        assertEquals(reported[0], reported[1])
        verify(exactly = 2) { uploadFailureNotifier.notifyUploadFailed(any()) }
    }

    @Test
    fun `stops retrying when Drive rejects the grant`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws httpError(401, "")
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        // Asking again a second later cannot restore a revoked grant.
        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        assertEquals(1, reported.size)
    }

    /**
     * A throttle is transient and, unlike the sync loop, this path has no later tick to pick it
     * up - so it is retried rather than treated as terminal, just not promptly.
     */
    @Test
    fun `keeps retrying a throttle, after a longer wait`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws
            httpError(403, """{"error":{"errors":[{"reason":"userRateLimitExceeded"}]}}""")
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        uploader.enqueue(sourceFile(), "My Recording.m4a")
        advanceUntilIdle()

        coVerify(exactly = SavedRecordingUploader.MAX_ATTEMPTS) {
            driveCloudStorage.uploadSavedRecording(any(), any(), any())
        }
    }

    /**
     * The attempt count alone would be identical with the ordinary 2s backoff, so this checks the
     * clock: nothing may go back to a throttled Drive before the longer wait has elapsed.
     */
    @Test
    fun `waits out a throttle before trying again`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws
            httpError(403, """{"error":{"errors":[{"reason":"userRateLimitExceeded"}]}}""")
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        uploader.enqueue(sourceFile(), "My Recording.m4a")
        advanceTimeBy(3_000)

        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }

        advanceUntilIdle()
        coVerify(exactly = SavedRecordingUploader.MAX_ATTEMPTS) {
            driveCloudStorage.uploadSavedRecording(any(), any(), any())
        }
    }

    @Test
    fun `retries an ordinary failure promptly`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws
            RuntimeException("transient")
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        uploader.enqueue(sourceFile(), "My Recording.m4a")
        advanceTimeBy(3_000)

        // Unlike a throttle, this one is back inside a few seconds.
        coVerify(exactly = 2) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
    }

    /**
     * A timed-out attempt must be retryable rather than fatal, and must leave the lock usable.
     * Reordering the `TimeoutCancellationException` catch after the `CancellationException`
     * rethrow would make a timeout read as the caller going away, and nothing else would notice.
     */
    @Test
    fun `retries an attempt that times out, and frees the lock for the next save`() = runTest {
        var calls = 0
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } coAnswers {
            calls++
            if (calls == 1) awaitCancellation() else "drive-id"
        }
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile("a.m4a"), "a.m4a")
            uploader.enqueue(sourceFile("b.m4a"), "b.m4a")
        }

        assertEquals("the hung attempt must be retried, and b must get through", 3, calls)
        assertTrue("a timeout is not a failure to report", reported.isEmpty())
    }

    @Test
    fun `treats a plain 403 as a dead grant and stops`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws
            httpError(403, """{"error":{"errors":[{"reason":"insufficientPermissions"}]}}""")
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        uploader.enqueue(sourceFile(), "My Recording.m4a")
        advanceUntilIdle()

        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
    }

    @Test
    fun `stops retrying when the Drive account is out of space`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws
            httpError(403, """{"error":{"errors":[{"reason":"storageQuotaExceeded"}]}}""")
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        uploader.enqueue(sourceFile(), "My Recording.m4a")
        advanceUntilIdle()

        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
    }

    @Test
    fun `stops retrying when the user leaves Wi-Fi part way through`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
            every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns false
            throw RuntimeException("transient")
        }
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        // Wi-Fi never returns here; the remaining attempts would have gone out over cellular
        // against the user's setting.
        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        // Nor is the copy probed for: the transport does not return within
        // TRANSPORT_RETURN_TIMEOUT_MS, and a probe without one would hold the upload lock for the
        // whole connect timeout before the user hears anything.
        coVerify(exactly = 0) { driveCloudStorage.findSavedRecording(any()) }
        // Losing the transport is not a choice the user made, so they are still told.
        assertEquals(1, reported.size)
    }

    /**
     * Issue #141: a Wi-Fi drop right after Drive commits. Once the transport returns, the resumed
     * attempt's own probe finds the copy (#212), so nothing is sent twice or reported.
     */
    @Test
    fun `says nothing when the transport returns and the copy turns out to have landed`() =
        runTest {
            coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
                every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns false
                throw RuntimeException("connection reset after the bytes were accepted")
            }
            coEvery { driveCloudStorage.findSavedRecording(any()) } returns "drive-id"
            val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

            val reported = withFailureCollector(uploader) {
                uploader.enqueue(sourceFile(), "My Recording.m4a")
                launch {
                    delay(15_000)
                    every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns
                        true
                }
            }

            coVerify(exactly = 1) { driveCloudStorage.findSavedRecording(any()) }
            assertTrue("the copy is on Drive, so there is nothing to report", reported.isEmpty())
            verify(exactly = 0) { uploadFailureNotifier.notifyUploadFailed(any()) }
        }

    @Test
    fun `resumes its remaining attempts when the transport returns`() = runTest {
        var attempts = 0
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
            attempts++
            if (attempts > 1) return@answers "drive-id"
            loseWifiFor(15_000)
            throw RuntimeException("connection reset")
        }
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        assertEquals(2, attempts)
        assertTrue("the second attempt reached Drive", reported.isEmpty())
        verify(exactly = 0) { uploadFailureNotifier.notifyUploadFailed(any()) }
    }

    /** Back after the last poll, as it is when the process was frozen for the rest of the wait. */
    @Test
    fun `resumes when the transport is back by the time the wait runs out`() = runTest {
        var attempts = 0
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
            attempts++
            if (attempts > 1) return@answers "drive-id"
            loseWifiFor(SavedRecordingUploader.TRANSPORT_RETURN_TIMEOUT_MS + 1_000)
            throw RuntimeException("connection reset")
        }
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        assertEquals(2, attempts)
        assertTrue("the second attempt reached Drive", reported.isEmpty())
    }

    @Test
    fun `resumes after a loss that came before any transfer`() = runTest {
        var checks = 0
        coEvery { driveCloudStorage.checkReachable() } coAnswers {
            checks++
            if (checks == 1) {
                loseWifiFor(15_000)
                throw ConnectException("network is unreachable")
            }
        }
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } returns "drive-id"
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        assertTrue(reported.isEmpty())
    }

    @Test
    fun `a transport that drops after every attempt still gets only three, then a report`() =
        runTest {
            coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
                loseWifiFor(45_000)
                throw RuntimeException("transient")
            }
            val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

            val reported = withFailureCollector(uploader) {
                uploader.enqueue(sourceFile(), "My Recording.m4a")
            }

            coVerify(exactly = SavedRecordingUploader.MAX_ATTEMPTS) {
                driveCloudStorage.uploadSavedRecording(any(), any(), any())
            }
            assertEquals(1, reported.size)
        }

    @Test
    fun `a run waiting for its transport does not hold up the next save`() = runTest {
        var firstAttempts = 0
        var secondStartedAt: Long? = null
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } coAnswers {
            if (secondArg<String>() == "b.m4a") {
                secondStartedAt = testScheduler.currentTime
            } else if (++firstAttempts == 1) {
                // Long enough for the second save to be queued on the lock before Wi-Fi goes.
                delay(1_000)
                loseWifiFor(30_000)
                throw RuntimeException("connection reset")
            }
            "drive-id"
        }
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile("a.m4a"), "a.m4a")
            uploader.enqueue(sourceFile("b.m4a"), "b.m4a")
        }

        assertEquals(2, firstAttempts)
        assertTrue("the second save waited: $secondStartedAt", secondStartedAt!! < 30_000)
        assertTrue(reported.isEmpty())
    }

    private fun TestScope.loseWifiFor(lossMs: Long) {
        every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns false
        launch {
            delay(lossMs)
            every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns true
        }
    }

    @Test
    fun `reports when the transport returns but the last attempts fail too`() = runTest {
        var attempts = 0
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
            attempts++
            if (attempts == 1) {
                every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns false
            }
            throw RuntimeException("transient")
        }
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
            launch {
                delay(15_000)
                every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns true
            }
        }

        assertEquals(SavedRecordingUploader.MAX_ATTEMPTS, attempts)
        assertEquals(1, reported.size)
    }

    /** The wait is bounded: a transport that never comes back is reported, not waited on forever. */
    @Test
    fun `reports only once the wait for the transport has run out`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
            every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns false
            throw RuntimeException("transient")
        }
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = mutableListOf<String>()
        val collector = launch { uploader.uploadFailures.collect { reported += it } }

        uploader.enqueue(sourceFile(), "My Recording.m4a")
        advanceTimeBy(SavedRecordingUploader.TRANSPORT_RETURN_TIMEOUT_MS / 2)
        assertTrue("the transport may still come back", reported.isEmpty())

        // One bound, not a second one on the way to the report.
        advanceTimeBy(SavedRecordingUploader.TRANSPORT_RETURN_TIMEOUT_MS * 3 / 4)
        assertEquals(1, reported.size)
        collector.cancel()
        coVerify(exactly = 0) { driveCloudStorage.findSavedRecording(any()) }
    }

    @Test
    fun `reports without probing when the last attempt loses the transport for good`() = runTest {
        var attempts = 0
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
            attempts++
            if (attempts == SavedRecordingUploader.MAX_ATTEMPTS) {
                every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns false
            }
            throw RuntimeException("transient")
        }
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        assertEquals(SavedRecordingUploader.MAX_ATTEMPTS, attempts)
        assertEquals(1, reported.size)
        // One ahead of each retry, and no final one.
        coVerify(exactly = SavedRecordingUploader.MAX_ATTEMPTS - 1) {
            driveCloudStorage.findSavedRecording(any())
        }
    }

    @Test
    fun `says nothing when the last attempt loses the transport and the copy had landed`() =
        runTest {
            var attempts = 0
            coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
                attempts++
                if (attempts == SavedRecordingUploader.MAX_ATTEMPTS) {
                    every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns
                        false
                    launch {
                        delay(15_000)
                        every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns
                            true
                    }
                }
                throw RuntimeException("connection reset after the bytes were accepted")
            }
            var probes = 0
            coEvery { driveCloudStorage.findSavedRecording(any()) } answers {
                probes++
                if (probes < SavedRecordingUploader.MAX_ATTEMPTS) null else "drive-id"
            }
            val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

            val reported = withFailureCollector(uploader) {
                uploader.enqueue(sourceFile(), "My Recording.m4a")
            }

            assertEquals(SavedRecordingUploader.MAX_ATTEMPTS, attempts)
            assertEquals("two in-attempt probes, then the final one", 3, probes)
            assertTrue("the copy is on Drive, so there is nothing to report", reported.isEmpty())
        }

    @Test
    fun `says nothing when the user turns uploads off while waiting for the transport`() =
        runTest {
            val mode = MutableStateFlow(CloudUploadMode.WIFI_ONLY)
            every { appPreferences.cloudUploadMode } returns mode
            coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
                every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns false
                throw RuntimeException("transient")
            }
            val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

            val reported = withFailureCollector(uploader) {
                uploader.enqueue(sourceFile(), "My Recording.m4a")
                launch {
                    delay(15_000)
                    mode.value = CloudUploadMode.OFF
                }
            }

            assertTrue("declining the copy must be silent", reported.isEmpty())
            verify(exactly = 0) { uploadFailureNotifier.notifyUploadFailed(any()) }
            coVerify(exactly = 0) { driveCloudStorage.findSavedRecording(any()) }
        }

    /**
     * Turning uploads off mid-retry is the user declining the copy, so it ends silently - unlike
     * losing the transport, which is not a decision they made.
     */
    @Test
    fun `says nothing when the user turns uploads off part way through`() = runTest {
        val mode = MutableStateFlow(CloudUploadMode.WIFI_ONLY)
        every { appPreferences.cloudUploadMode } returns mode
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
            mode.value = CloudUploadMode.OFF
            throw RuntimeException("transient")
        }
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        assertTrue("declining the copy must be silent", reported.isEmpty())
    }

    /** The in-app half must survive the notification half failing, or a failure goes unreported. */
    @Test
    fun `still reports in app when the notification cannot be posted`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws
            RuntimeException("Drive is down")
        every { uploadFailureNotifier.notifyUploadFailed(any()) } throws
            SecurityException("notifications are blocked")
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        assertEquals(1, reported.size)
    }

    @Test
    fun `tells the user the same thing in the app and in the notification`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws
            RuntimeException("Drive is down")
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        verify(exactly = 1) { uploadFailureNotifier.notifyUploadFailed(reported.single()) }
    }

    @Test
    fun `runs one upload at a time however many saves arrive`() = runTest {
        var inFlight = 0
        var maxInFlight = 0
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } coAnswers {
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            delay(1_000)
            inFlight--
            "drive-id"
        }
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        uploader.enqueue(sourceFile("a.m4a"), "a.m4a")
        uploader.enqueue(sourceFile("b.m4a"), "b.m4a")
        uploader.enqueue(sourceFile("c.m4a"), "c.m4a")
        advanceUntilIdle()

        assertEquals("uploads must not run in parallel", 1, maxInFlight)
        coVerify(exactly = 3) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
    }

    @Test
    fun `takes the file out of the caller's hands so the save's cleanup cannot delete it`() =
        runTest {
            coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } returns "drive-id"
            val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
            val source = sourceFile()

            uploader.enqueue(source, "My Recording.m4a")

            // The save's `finally` runs the moment enqueue returns, before the upload coroutine
            // has had a chance to start. The file it would delete is already gone from there.
            assertFalse("the source file must have been moved away", source.exists())

            advanceUntilIdle()
            coVerify { driveCloudStorage.uploadSavedRecording(any(), "My Recording.m4a", any()) }
        }

    @Test
    fun `deletes the staged copy whatever the outcome`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws
            RuntimeException("Drive is down")
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        uploader.enqueue(sourceFile(), "My Recording.m4a")
        advanceUntilIdle()

        assertTrue(
            "no staged file may survive the upload",
            stagingDir().listFiles().orEmpty().isEmpty()
        )
    }

    @Test
    fun `deletes the staged copy when the upload is refused outright`() = runTest {
        every { appPreferences.cloudUploadMode } returns flowOf(CloudUploadMode.OFF)
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        uploader.enqueue(sourceFile(), "My Recording.m4a")
        advanceUntilIdle()

        assertTrue(
            "a refused upload must not leave cache litter",
            stagingDir().listFiles().orEmpty().isEmpty()
        )
    }

    @Test
    fun `sweeps a staged file an earlier process death abandoned, keeping recent ones`() =
        runTest {
            coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } returns "drive-id"
            val staging = stagingDir().apply { mkdirs() }
            val abandoned = File(staging, "abandoned.m4a").apply {
                writeBytes(ByteArray(4))
                setLastModified(System.currentTimeMillis() - 25 * 60 * 60 * 1000L)
            }
            val recent = File(staging, "recent.m4a").apply { writeBytes(ByteArray(4)) }

            val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
            uploader.enqueue(sourceFile(), "My Recording.m4a")
            advanceUntilIdle()

            assertFalse("the abandoned staged file must be swept", abandoned.exists())
            assertTrue("a recent staged file belongs to a live upload", recent.exists())
        }

    /** Issue #92: a dropped connection after Drive stored the bytes must not upload again. */
    @Test
    fun `does not re-upload a copy a dropped connection had already landed`() = runTest {
        val stamped = mutableListOf<String>()
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
            stamped += thirdArg<String>()
            throw RuntimeException("connection reset after the bytes were accepted")
        }
        val probed = mutableListOf<String>()
        coEvery { driveCloudStorage.findSavedRecording(any()) } answers {
            probed += firstArg<String>()
            "drive-id"
        }

        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        // The probe must ask for the id the upload stamped, or it is identifying the copy by
        // something other than this run and could match an unrelated recording's file.
        assertEquals(stamped, probed)
        assertTrue("a copy that did land is a success, not a failure", reported.isEmpty())
        verify(exactly = 0) { uploadFailureNotifier.notifyUploadFailed(any()) }
    }

    @Test
    fun `stamps one id per run, and a different one on the next run`() = runTest {
        val stamped = mutableListOf<String>()
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
            stamped += thirdArg<String>()
            "drive-id"
        }

        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        uploader.enqueue(sourceFile("one.m4a"), "My Recording.m4a")
        advanceUntilIdle()
        uploader.enqueue(sourceFile("two.m4a"), "My Recording.m4a")
        advanceUntilIdle()

        assertEquals(2, stamped.size)
        assertEquals(
            "two saves of the same name must not share a run id, or each could claim the " +
                "other's copy as its own backup",
            2,
            stamped.toSet().size
        )
    }

    /**
     * The last attempt is a third of the window #92 describes, and telling the user their backup
     * failed while the copy is in `BackRecorder/` is the one report that is simply untrue.
     */
    @Test
    fun `says nothing when the final attempt turns out to have landed`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws
            RuntimeException("connection reset after the bytes were accepted")
        var probes = 0
        coEvery { driveCloudStorage.findSavedRecording(any()) } answers {
            probes++
            if (probes < SavedRecordingUploader.MAX_ATTEMPTS) null else "drive-id"
        }

        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        assertTrue("the copy is on Drive, so there is nothing to report", reported.isEmpty())
        verify(exactly = 0) { uploadFailureNotifier.notifyUploadFailed(any()) }
    }

    /** The other route out of the loop: Drive committed, then answered with a dead grant. */
    @Test
    fun `says nothing when a terminal response followed a commit that landed`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws
            httpError(401, """{"error":{"errors":[{"reason":"authError"}]}}""")
        coEvery { driveCloudStorage.findSavedRecording(any()) } returns "drive-id"

        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        assertTrue("the copy is on Drive, so there is nothing to report", reported.isEmpty())
    }

    /** Nothing of this run's can be on Drive yet, so the request would be spent for nothing. */
    @Test
    fun `does not look for an earlier copy before the first attempt`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } returns "drive-id"

        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        uploader.enqueue(sourceFile(), "My Recording.m4a")
        advanceUntilIdle()

        coVerify(exactly = 0) { driveCloudStorage.findSavedRecording(any()) }
    }

    @Test
    fun `retries normally when no earlier copy is on Drive`() = runTest {
        var attempts = 0
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } answers {
            attempts++
            throw RuntimeException("transient")
        }
        coEvery { driveCloudStorage.findSavedRecording(any()) } returns null

        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        assertEquals(SavedRecordingUploader.MAX_ATTEMPTS, attempts)
        assertEquals(1, reported.size)
    }

    @Test
    fun `uploads anyway when the check for an earlier copy cannot be answered`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws
            RuntimeException("transient")
        coEvery { driveCloudStorage.findSavedRecording(any()) } throws
            RuntimeException("the listing failed too")

        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = SavedRecordingUploader.MAX_ATTEMPTS) {
            driveCloudStorage.uploadSavedRecording(any(), any(), any())
        }
        assertEquals(1, reported.size)
    }

    /**
     * Issue #199: a per-app firewall lets every request stall for minutes, and the user heard
     * nothing about a lost backup for as long as those stalls added up to.
     */
    @Test
    fun `reports within two minutes when Drive never answers`() = runTest {
        blackholeDrive()
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = mutableListOf<String>()
        val collector = launch { uploader.uploadFailures.collect { reported += it } }

        uploader.enqueue(sourceFile(), "My Recording.m4a")
        advanceTimeBy(2 * 60_000L)

        assertEquals(1, reported.size)
        verify(exactly = 1) { uploadFailureNotifier.notifyUploadFailed(any()) }
        coVerify(exactly = 0) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        coVerify(exactly = 0) { driveCloudStorage.findSavedRecording(any()) }
        collector.cancel()
    }

    @Test
    fun `reports two saves promptly when Drive never answers either`() = runTest {
        blackholeDrive()
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = mutableListOf<String>()
        val collector = launch { uploader.uploadFailures.collect { reported += it } }

        uploader.enqueue(sourceFile("a.m4a"), "a.m4a")
        uploader.enqueue(sourceFile("b.m4a"), "b.m4a")
        advanceTimeBy(4 * 60_000L)

        assertEquals(2, reported.size)
        collector.cancel()
    }

    @Test
    fun `starts no second transfer when Drive goes silent after the first`() = runTest {
        blackholeDrive()
        coEvery { driveCloudStorage.checkReachable() } returns Unit
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } throws
            RuntimeException("connection reset")
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val reported = mutableListOf<String>()
        val collector = launch { uploader.uploadFailures.collect { reported += it } }

        uploader.enqueue(sourceFile(), "My Recording.m4a")
        advanceTimeBy(2 * 60_000L)

        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        assertEquals(1, reported.size)
        verify(exactly = 1) { uploadFailureNotifier.notifyUploadFailed(any()) }
        collector.cancel()
    }

    /** A blocking socket call ignores cancellation, so the wait has to be left, not cancelled. */
    private fun blackholeDrive() {
        val stall: suspend () -> Nothing = {
            withContext(NonCancellable) { delay(STALLED_REQUEST_MS) }
            throw SocketTimeoutException("failed to connect")
        }
        coEvery { driveCloudStorage.checkReachable() } coAnswers { stall() }
        coEvery { driveCloudStorage.findSavedRecording(any()) } coAnswers { stall() }
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } coAnswers { stall() }
    }

    @Test
    fun `starts no transfer when the connection to Drive is refused`() = runTest {
        coEvery { driveCloudStorage.checkReachable() } throws ConnectException("no route")
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = 0) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        assertEquals(1, reported.size)
    }

    @Test
    fun `uploads once Drive answers again within the run`() = runTest {
        var checks = 0
        coEvery { driveCloudStorage.checkReachable() } coAnswers {
            checks++
            if (checks == 1) throw SocketTimeoutException("failed to connect")
        }
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } returns "drive-id"
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        assertEquals(2, checks)
        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        assertTrue(reported.isEmpty())
    }

    @Test
    fun `waits for a Drive that is slow to answer`() = runTest {
        coEvery { driveCloudStorage.checkReachable() } coAnswers { delay(25_000L) }
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } returns "drive-id"
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = 1) { driveCloudStorage.checkReachable() }
        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        assertTrue(reported.isEmpty())
    }

    /** Only silence means unreachable; an answer, even an error, leaves the verdict to the upload. */
    @Test
    fun `uploads anyway when the reachability check is refused rather than unanswered`() = runTest {
        coEvery { driveCloudStorage.checkReachable() } throws httpError(500, "")
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } returns "drive-id"
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        assertTrue(reported.isEmpty())
    }

    @Test
    fun `does not cut short a transfer that outlasts the reachability bound`() = runTest {
        coEvery { driveCloudStorage.uploadSavedRecording(any(), any(), any()) } coAnswers {
            delay(5 * 60_000L)
            "drive-id"
        }
        val uploader = buildUploader(CoroutineScope(StandardTestDispatcher(testScheduler)))

        val reported = withFailureCollector(uploader) {
            uploader.enqueue(sourceFile(), "My Recording.m4a")
        }

        coVerify(exactly = 1) { driveCloudStorage.uploadSavedRecording(any(), any(), any()) }
        assertTrue(reported.isEmpty())
    }

    private companion object {
        const val STALLED_REQUEST_MS = 320_000L
        val RECORDING_BYTES = ByteArray(16) { it.toByte() }
    }
}
