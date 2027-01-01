package com.backrecorderapp.data.cloud

import com.backrecorderapp.diagnostics.NoOpCrashReporter

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.CloudUploadMode
import com.backrecorderapp.data.segment.SegmentManager
import com.backrecorderapp.domain.BlockReason
import com.backrecorderapp.domain.GateResult
import com.backrecorderapp.domain.SubscriptionGate
import com.google.api.client.http.HttpHeaders
import com.google.api.client.http.HttpResponseException
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Drives the sync loop itself on a virtual clock.
 *
 * The loop is the part of this feature that historically failed silently: it can look alive while
 * uploading nothing, keep hammering Drive after the grant is gone, or delete recordings it was
 * meant to rescue. None of that is visible from a single-call unit test, so these tests advance
 * time through real ticks and assert on what the loop actually did to Drive.
 *
 * `CloudSyncManager` takes its dispatcher via `@IoDispatcher`, which is what lets `delay()` here
 * resolve against `runTest`'s scheduler instead of costing 30 real seconds per tick.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CloudSyncManagerTest {

    private companion object {
        private const val TICK_MS = 30_000L
        private const val HOUR_MS = 60 * 60 * 1000L
    }

    private lateinit var context: Context
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var capabilities: NetworkCapabilities
    private lateinit var driveCloudStorage: DriveCloudStorage
    private lateinit var segmentManager: SegmentManager
    private lateinit var appPreferences: AppPreferences
    private lateinit var subscriptionGate: SubscriptionGate

    /** The upload queue, oldest first; a segment leaves it once marked uploaded, as in Room. */
    private val pending = mutableListOf<SegmentEntity>()

    private lateinit var uploadMode: MutableStateFlow<CloudUploadMode>
    private lateinit var statusResolved: MutableStateFlow<Boolean>

    @Before
    fun setup() {
        mockkStatic(Log::class)
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0

        context = mockk(relaxed = true)
        connectivityManager = mockk(relaxed = true)
        capabilities = mockk(relaxed = true)
        driveCloudStorage = mockk(relaxed = true)
        segmentManager = mockk(relaxed = true)
        appPreferences = mockk(relaxed = true)
        subscriptionGate = mockk(relaxed = true)

        every { context.getSystemService(ConnectivityManager::class.java) } returns
            connectivityManager
        every { connectivityManager.activeNetwork } returns mockk(relaxed = true)
        every { connectivityManager.getNetworkCapabilities(any()) } returns capabilities
        onWifi()

        uploadMode = MutableStateFlow(CloudUploadMode.WIFI_ONLY)
        statusResolved = MutableStateFlow(true)

        every { appPreferences.cloudUploadMode } returns uploadMode
        every { subscriptionGate.statusResolved } returns statusResolved
        coEvery { subscriptionGate.checkCloudAccess() } returns GateResult.Allowed
        coEvery { appPreferences.pendingRecoveryFolder } returns MutableStateFlow(null)

        every { driveCloudStorage.isInitialized } returns true
        coEvery { driveCloudStorage.listStagingFiles() } returns emptyList()

        pending.clear()
        coEvery { segmentManager.newestPendingUpload(any()) } answers {
            pending.lastOrNull { it.id !in firstArg<Collection<String>>() }
        }
        coEvery { segmentManager.oldestPendingUpload(any()) } answers {
            pending.firstOrNull { it.id !in firstArg<Collection<String>>() }
        }
        coEvery { segmentManager.markAsUploaded(any(), any()) } answers {
            pending.removeAll { it.id == firstArg<String>() }
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    private fun onWifi() {
        every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns true
        every { capabilities.hasCapability(any()) } returns true
    }

    private fun onCellular() {
        every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns false
        every { capabilities.hasCapability(any()) } returns true
    }

    private fun segment(id: String) = mockk<SegmentEntity>(relaxed = true).also {
        every { it.id } returns id
        // A real temp file so the loop's File(...).exists() guard passes.
        every { it.filePath } returns File.createTempFile("seg_$id", ".m4a")
            .also { f -> f.deleteOnExit() }.absolutePath
    }

    /** Accepts every upload, returning the segment ids in the order they reached Drive. */
    private fun recordUploads(onUpload: (count: Int) -> Unit = {}): List<String> {
        val uploaded = mutableListOf<String>()
        coEvery { driveCloudStorage.uploadSegment(any()) } answers {
            val path = firstArg<File>().absolutePath
            uploaded += pending.single { it.filePath == path }.id
            onUpload(uploaded.size)
            "cloud"
        }
        return uploaded
    }

    private fun httpError(status: Int, content: String): HttpResponseException =
        HttpResponseException.Builder(status, "test", HttpHeaders())
            .setContent(content)
            .build()

    private fun manager(scheduler: kotlinx.coroutines.test.TestCoroutineScheduler) =
        CloudSyncManager(
            context = context,
            driveCloudStorage = driveCloudStorage,
            segmentManager = segmentManager,
            appPreferences = appPreferences,
            subscriptionGate = subscriptionGate,
            crashReporter = NoOpCrashReporter,
            ioDispatcher = StandardTestDispatcher(scheduler)
        )

    @Test
    fun `uploads pending segments and records the cloud id`() = runTest {
        pending += segment("a")
        coEvery { driveCloudStorage.uploadSegment(any()) } returns "cloud-a"

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(1)

        coVerify(exactly = 1) { segmentManager.markAsUploaded("a", "cloud-a") }
        sync.stopSync()
    }

    @Test
    fun `does not upload while the subscription gate is blocked`() = runTest {
        coEvery { subscriptionGate.checkCloudAccess() } returns
            GateResult.Blocked(BlockReason.CLOUD_STORAGE_PREMIUM_ONLY)
        pending += segment("a")

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(TICK_MS * 3)

        coVerify(exactly = 0) { driveCloudStorage.uploadSegment(any()) }
        // Critically, a blocked gate must not rewrite the user's preference: at launch billing
        // has not answered yet, and persisting OFF there erased paying subscribers' settings.
        coVerify(exactly = 0) { appPreferences.setCloudUploadMode(any()) }
        sync.stopSync()
    }

    /**
     * A loop refusing every tick must be visible in a release build (#107), but as one line per
     * change of reason rather than one per tick.
     */
    @Test
    fun `logs each change in why sync is refused once, at a level release keeps`() = runTest {
        every { driveCloudStorage.isInitialized } returns false

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(TICK_MS * 5)

        verify(exactly = 1) { Log.w(any(), "Cloud sync paused: DRIVE_NOT_AUTHORIZED") }

        onCellular()
        every { driveCloudStorage.isInitialized } returns true
        advanceTimeBy(TICK_MS * 5)

        verify(exactly = 1) { Log.w(any(), "Cloud sync paused: NO_SUITABLE_NETWORK") }

        onWifi()
        advanceTimeBy(TICK_MS * 5)

        verify(exactly = 1) { Log.w(any(), "Cloud sync gates passed; syncing") }
        verify(exactly = 1) { Log.w(any(), "Cloud sync paused: DRIVE_NOT_AUTHORIZED") }
        sync.stopSync()
    }

    @Test
    fun `logs once that the gates passed, and nothing more while sync runs normally`() = runTest {
        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(TICK_MS * 5)

        verify(exactly = 1) { Log.w(any(), "Cloud sync gates passed; syncing") }
        verify(exactly = 1) { Log.w(any(), any<String>()) }

        sync.stopSync()
        sync.stopSync()
        verify(exactly = 1) { Log.w(any(), "Cloud sync stopped") }
    }

    @Test
    fun `names each gate that can refuse`() = runTest {
        val sync = manager(testScheduler)

        uploadMode.value = CloudUploadMode.OFF
        sync.startSync()
        advanceTimeBy(TICK_MS)
        verify(exactly = 1) { Log.w(any(), "Cloud sync paused: UPLOADS_OFF") }

        uploadMode.value = CloudUploadMode.WIFI_ONLY
        statusResolved.value = false
        advanceTimeBy(TICK_MS)
        verify(exactly = 1) { Log.w(any(), "Cloud sync paused: BILLING_UNRESOLVED") }

        statusResolved.value = true
        coEvery { subscriptionGate.checkCloudAccess() } returns
            GateResult.Blocked(BlockReason.CLOUD_STORAGE_PREMIUM_ONLY)
        advanceTimeBy(TICK_MS)
        verify(exactly = 1) { Log.w(any(), "Cloud sync paused: NOT_ENTITLED") }
        sync.stopSync()
    }

    /**
     * A restart that passes immediately - the user connecting Drive - must still log, or the
     * release log's last word stays the earlier loop's "paused" while sync is in fact running.
     */
    @Test
    fun `a restarted loop logs its first evaluation again`() = runTest {
        every { driveCloudStorage.isInitialized } returns false
        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(TICK_MS)

        sync.startSync()
        advanceTimeBy(TICK_MS)
        verify(exactly = 2) { Log.w(any(), "Cloud sync paused: DRIVE_NOT_AUTHORIZED") }

        every { driveCloudStorage.isInitialized } returns true
        sync.startSync()
        advanceTimeBy(1)
        verify(exactly = 1) { Log.w(any(), "Cloud sync gates passed; syncing") }
        sync.stopSync()
    }

    @Test
    fun `waits for billing to answer before acting on the gate`() = runTest {
        statusResolved.value = false
        pending += segment("a")

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(TICK_MS * 2)
        coVerify(exactly = 0) { driveCloudStorage.uploadSegment(any()) }

        // Once billing answers, the very next tick proceeds - no restart needed.
        coEvery { driveCloudStorage.uploadSegment(any()) } returns "cloud-a"
        statusResolved.value = true
        advanceTimeBy(TICK_MS * 2)

        coVerify(atLeast = 1) { driveCloudStorage.uploadSegment(any()) }
        sync.stopSync()
    }

    @Test
    fun `does not upload on cellular while the mode is wifi only`() = runTest {
        onCellular()
        pending += segment("a")

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(TICK_MS * 3)

        coVerify(exactly = 0) { driveCloudStorage.uploadSegment(any()) }
        sync.stopSync()
    }

    @Test
    fun `leaving wifi part-way through a backlog stops the uploads at once`() = runTest {
        pending += (1..10).map { segment("s$it") }
        val uploaded = recordUploads(onUpload = { count -> if (count == 3) onCellular() })

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(TICK_MS * 3)
        sync.stopSync()

        assertEquals("Uploaded: $uploaded", 3, uploaded.size)
    }

    @Test
    fun `uploads at most twenty segments per tick`() = runTest {
        pending += (1..25).map { segment("s$it") }
        coEvery { driveCloudStorage.uploadSegment(any()) } returns "cloud"

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(1)

        coVerify(exactly = 20) { driveCloudStorage.uploadSegment(any()) }
        sync.stopSync()
    }

    @Test
    fun `segments completed during a backlog go ahead of it, and the backlog still drains`() =
        runTest {
            val backlog = (1..50).map { segment("old$it") }
            pending += backlog
            val uploaded = recordUploads(onUpload = { count ->
                if (count == 5) pending += segment("fresh-mid-tick")
            })

            val sync = manager(testScheduler)
            sync.startSync()
            advanceTimeBy(1)
            assertTrue(
                "A segment completed mid-tick waited: $uploaded",
                uploaded.indexOf("fresh-mid-tick") in 5..6
            )

            pending += segment("fresh-between-ticks")
            advanceTimeBy(TICK_MS)
            assertEquals("fresh-between-ticks", uploaded[20])

            advanceTimeBy(TICK_MS * 2)
            assertEquals(
                backlog.map { it.id }.toSet() + "fresh-mid-tick" + "fresh-between-ticks",
                uploaded.toSet()
            )
            assertEquals("Nothing may be uploaded twice", 52, uploaded.size)
            sync.stopSync()
        }

    /** The oldest audio is what retention deletes next, so it cannot wait for the backlog's end. */
    @Test
    fun `the oldest segments keep uploading while newer ones go first`() = runTest {
        pending += (1..50).map { segment("old$it") }
        val uploaded = recordUploads()

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(1)

        assertEquals(listOf("old50", "old1", "old49", "old2"), uploaded.take(4))
        sync.stopSync()
    }

    @Test
    fun `segments that keep failing at the head do not block the others`() = runTest {
        pending += segment("good")
        pending += (1..12).map { segment("bad$it") }
        val badPaths = pending.drop(1).map { it.filePath }
        coEvery { driveCloudStorage.uploadSegment(any()) } answers {
            if (firstArg<File>().absolutePath in badPaths) throw httpError(500, "backendError")
            "cloud-good"
        }

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(1)

        coVerify(exactly = 1) { segmentManager.markAsUploaded("good", "cloud-good") }
        coVerify(exactly = 13) { driveCloudStorage.uploadSegment(any()) }
        sync.stopSync()
    }

    @Test
    fun `a pending segment whose file is gone is skipped`() = runTest {
        pending += segment("good")
        pending += segment("gone").also { File(it.filePath).delete() }
        coEvery { driveCloudStorage.uploadSegment(any()) } returns "cloud-good"

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(1)

        coVerify(exactly = 1) { driveCloudStorage.uploadSegment(any()) }
        coVerify(exactly = 1) { segmentManager.markAsUploaded("good", "cloud-good") }
        sync.stopSync()
    }

    /** Left set, it would turn a later account's few aged files into an unannounced recovery. */
    @Test
    fun `an empty staging folder ends any pending recovery`() = runTest {
        coEvery { appPreferences.pendingRecoveryFolder } returns MutableStateFlow("recovery_x")

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(1)

        coVerify(exactly = 1) { appPreferences.setPendingRecoveryFolder(null) }
        sync.stopSync()
    }

    @Test
    fun `a grant lost during the scan does not end a pending recovery`() = runTest {
        coEvery { appPreferences.pendingRecoveryFolder } returns MutableStateFlow("recovery_x")
        coEvery { driveCloudStorage.listStagingFiles() } answers {
            every { driveCloudStorage.isInitialized } returns false
            emptyList()
        }

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(1)

        coVerify(exactly = 1) { driveCloudStorage.listStagingFiles() }
        coVerify(exactly = 0) { appPreferences.setPendingRecoveryFolder(any()) }
        sync.stopSync()
    }

    @Test
    fun `a recovery that moves nothing backs off`() = runTest {
        val now = System.currentTimeMillis()
        coEvery { driveCloudStorage.listStagingFiles() } returns
            listOf(DriveFileInfo("old", now - SegmentManager.MAX_SEGMENT_AGE_MS - 20 * HOUR_MS))
        coEvery { driveCloudStorage.moveToRecoveryFolder(any(), any()) } returns 0

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(1)
        advanceTimeBy(TICK_MS)
        coVerify(exactly = 1) { driveCloudStorage.moveToRecoveryFolder(any(), any()) }

        advanceTimeBy(TICK_MS)
        coVerify(exactly = 2) { driveCloudStorage.moveToRecoveryFolder(any(), any()) }
        sync.stopSync()
    }

    @Test
    fun `a large recovery lets fresh segments through between its batches`() = runTest {
        val now = System.currentTimeMillis()
        val stale = (0 until 120).map {
            DriveFileInfo("old_$it", now - SegmentManager.MAX_SEGMENT_AGE_MS - (it + 1) * 60_000L)
        }.toMutableList()
        coEvery { driveCloudStorage.listStagingFiles() } answers { stale.toList() }
        coEvery { driveCloudStorage.moveToRecoveryFolder(any(), any()) } answers {
            val batch = firstArg<List<String>>()
            stale.removeAll { it.id in batch }
            batch.size
        }
        // The announcement builds a platform notification, which the JVM cannot.
        coEvery { appPreferences.pendingRecoveryFolder } returns MutableStateFlow("recovery_x")
        val uploaded = recordUploads()

        val sync = manager(testScheduler)
        pending += segment("first")
        sync.startSync()
        advanceTimeBy(1)
        assertEquals("The first batch held the upload back", listOf("first"), uploaded)
        assertEquals("One tick must not move the whole recovery", 70, stale.size)

        pending += segment("second")
        advanceTimeBy(TICK_MS)
        assertEquals("A working recovery must not back off", listOf("first", "second"), uploaded)

        advanceTimeBy(TICK_MS)
        sync.stopSync()
        assertEquals("The recovery never finished", 0, stale.size)
        coVerify(exactly = 3) { driveCloudStorage.moveToRecoveryFolder(any(), any()) }
        coVerify(exactly = 3) { driveCloudStorage.moveToRecoveryFolder(any(), "recovery_x") }
        coVerify(exactly = 0) { driveCloudStorage.deleteFile(any()) }
    }

    @Test
    fun `a 401 asks the user to reconnect`() = runTest {
        pending += segment("a")
        coEvery { driveCloudStorage.uploadSegment(any()) } throws httpError(401, "unauthorized")

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(1)

        assertTrue(sync.needsReauth.value)
        assertFalse(sync.storageFull.value)
        sync.stopSync()
    }

    @Test
    fun `a full Drive is reported as full, not as an authorization problem`() = runTest {
        // Bundling this with the transient rate-limit reasons made the loop back off in silence
        // while the buffer kept evicting recordings that were never uploaded.
        pending += segment("a")
        coEvery { driveCloudStorage.uploadSegment(any()) } throws
            httpError(403, """{"error":{"errors":[{"reason":"storageQuotaExceeded"}]}}""")

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(1)

        assertTrue(sync.storageFull.value)
        assertFalse(sync.needsReauth.value)
        sync.stopSync()
    }

    @Test
    fun `throttling neither prompts for re-auth nor reports a full Drive`() = runTest {
        pending += segment("a")
        coEvery { driveCloudStorage.uploadSegment(any()) } throws
            httpError(403, """{"error":{"errors":[{"reason":"userRateLimitExceeded"}]}}""")

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(1)

        assertFalse(sync.needsReauth.value)
        assertFalse(sync.storageFull.value)
        sync.stopSync()
    }

    @Test
    fun `does not delete aged files while a recovery move is unfinished`() = runTest {
        // The regression this guards: cleanup deletes on the same "older than the buffer"
        // predicate the recovery scan uses, so running it after a partial move destroys exactly
        // the recordings still queued to be rescued.
        val now = System.currentTimeMillis()
        val stale = listOf(
            DriveFileInfo("old_1", now - SegmentManager.MAX_SEGMENT_AGE_MS - 5 * HOUR_MS),
            DriveFileInfo("old_2", now - SegmentManager.MAX_SEGMENT_AGE_MS - 2 * HOUR_MS)
        )
        coEvery { driveCloudStorage.listStagingFiles() } returns stale
        coEvery { driveCloudStorage.moveToRecoveryFolder(any(), any()) } returns 0

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(TICK_MS * 3)

        coVerify(atLeast = 1) { driveCloudStorage.moveToRecoveryFolder(any(), any()) }
        coVerify(exactly = 0) { driveCloudStorage.deleteFile(any()) }
        sync.stopSync()
    }

    @Test
    fun `a recent backlog beyond 24 hours is kept, never rescued`() = runTest {
        // A scan landing mid-drain: well over 24h of uploads, all of it recent.
        val now = System.currentTimeMillis()
        val files = (0 until 1500).map { DriveFileInfo("f$it", now - it * 60_000L) }
        coEvery { driveCloudStorage.listStagingFiles() } returns files

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(1)

        coVerify(exactly = 0) { driveCloudStorage.moveToRecoveryFolder(any(), any()) }
        coVerify(exactly = 0) { driveCloudStorage.deleteFile(any()) }
        sync.stopSync()
    }

    @Test
    fun `backs off instead of retrying a failing tick every interval`() = runTest {
        // A whole-tick failure, not a per-segment one: the listing is what every pass depends on.
        coEvery { driveCloudStorage.listStagingFiles() } throws httpError(500, "backendError")

        val sync = manager(testScheduler)
        sync.startSync()

        // Ticks land at 0, then +60s, +120s ... rather than every 30s.
        advanceTimeBy(1)
        coVerify(exactly = 1) { driveCloudStorage.listStagingFiles() }

        advanceTimeBy(TICK_MS)
        coVerify(exactly = 1) { driveCloudStorage.listStagingFiles() }

        advanceTimeBy(TICK_MS)
        coVerify(exactly = 2) { driveCloudStorage.listStagingFiles() }

        sync.stopSync()
    }

    @Test
    fun `one unusable segment does not stall the tick or trigger a back-off`() = runTest {
        // A single corrupt or rejected segment must not hold up the rest of the backlog, and
        // must not push the whole loop into a 15-minute back-off.
        pending += listOf(segment("good"), segment("bad"))
        coEvery { driveCloudStorage.uploadSegment(any()) } throws
            httpError(500, "backendError") andThen "cloud-good" andThenThrows
            httpError(500, "backendError")

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(1)

        // The second segment was still attempted...
        coVerify(exactly = 2) { driveCloudStorage.uploadSegment(any()) }
        coVerify(exactly = 1) { segmentManager.markAsUploaded("good", "cloud-good") }

        // ...and the next tick still lands on the normal interval.
        advanceTimeBy(TICK_MS)
        coVerify(exactly = 3) { driveCloudStorage.uploadSegment(any()) }

        sync.stopSync()
    }

    @Test
    fun `stopSync clears the prompts so they cannot outlive the account`() = runTest {
        pending += segment("a")
        coEvery { driveCloudStorage.uploadSegment(any()) } throws httpError(401, "unauthorized")

        val sync = manager(testScheduler)
        sync.startSync()
        advanceTimeBy(1)
        assertTrue(sync.needsReauth.value)

        sync.stopSync()

        assertFalse(sync.needsReauth.value)
        assertFalse(sync.storageFull.value)
    }

    @Test
    fun `racing starts leave exactly one loop, and stopSync ends it`() = runTest {
        pending += segment("a")
        coEvery { driveCloudStorage.uploadSegment(any()) } returns "cloud-a"

        val sync = manager(testScheduler)
        sync.startSync()
        sync.startSync()
        advanceTimeBy(1)

        // Two loops would upload twice per tick, and an orphaned one would survive the stop.
        coVerify(exactly = 1) { driveCloudStorage.uploadSegment(any()) }

        sync.stopSync()
        advanceTimeBy(TICK_MS * 5)

        coVerify(exactly = 1) { driveCloudStorage.uploadSegment(any()) }
    }
}
