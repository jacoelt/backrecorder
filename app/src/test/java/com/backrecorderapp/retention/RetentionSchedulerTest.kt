package com.backrecorderapp.retention

import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.RecordingStopReason
import com.backrecorderapp.data.segment.SegmentManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class RetentionSchedulerTest {

    private val minute = 60_000L
    private val hour = 60 * minute
    private val now = 1_000 * hour

    private val segmentManager = mockk<SegmentManager>(relaxed = true)
    private val appPreferences = mockk<AppPreferences>(relaxed = true)
    private val notifier = mockk<ExpiryWarningNotifier>(relaxed = true)
    private val work = FakeRetentionWork()
    private val stopReason = MutableStateFlow<RecordingStopReason?>(RecordingStopReason.UNEXPECTED)
    private val warningPosted = MutableStateFlow(false)
    private var segments = listOf<SegmentEntity>()

    private lateinit var scheduler: RetentionScheduler

    private class FakeRetentionWork : RetentionWork {
        var scheduledAt: Long? = null
        var cancelled = false
        override fun scheduleAt(time: Long) {
            scheduledAt = time
            cancelled = false
        }
        override fun cancel() {
            scheduledAt = null
            cancelled = true
        }
    }

    private fun segment(id: String, end: Long) = SegmentEntity(
        id = id, filePath = "/$id", waveformPath = "/$id.bin",
        startTime = end - minute, endTime = end, durationMs = minute, isComplete = true
    )

    @Before
    fun setup() {
        coEvery { segmentManager.getCompleteSegments() } answers { segments }
        coEvery { segmentManager.cleanUpSegments(any(), any()) } returns true
        every { appPreferences.recordingStopReason } returns stopReason
        every { appPreferences.expiryWarningPosted } returns warningPosted
        coEvery { appPreferences.setExpiryWarningPosted() } answers { warningPosted.value = true }
        scheduler = RetentionScheduler(segmentManager, appPreferences, work, notifier)
    }

    @Test
    fun `a stopped buffer runs next when its oldest segment reaches 72 hours`() = runTest {
        stopReason.value = RecordingStopReason.USER
        segments = listOf(segment("old", now - 50 * hour), segment("new", now - 2 * hour))

        scheduler.reschedule(now) { false }

        assertEquals(now - 50 * hour + 72 * hour, work.scheduledAt)
    }

    @Test
    fun `after an unexpected stop the warning comes 12 hours before the newest audio expires`() = runTest {
        segments = listOf(segment("old", now - 10 * hour), segment("new", now - hour))

        // The oldest expires at now + 62h, the warning is due at now + 59h: the warning is first.
        scheduler.reschedule(now) { false }

        assertEquals(now - hour + 72 * hour - 12 * hour, work.scheduledAt)
    }

    @Test
    fun `an empty buffer schedules nothing`() = runTest {
        scheduler.reschedule(now) { false }

        assertEquals(true, work.cancelled)
    }

    @Test
    fun `starting a recording replaces the stopped buffer's schedule with a recording check`() = runTest {
        segments = listOf(segment("old", now - 10 * hour))
        scheduler.reschedule(now) { false }

        scheduler.onRecordingStarted(now)

        assertEquals(now + RetentionPlan.RECORDING_CHECK_INTERVAL_MS, work.scheduledAt)
    }

    @Test
    fun `a run while recording neither prunes nor warns`() = runTest {
        segments = listOf(segment("new", now - 61 * hour))

        scheduler.runDue(now) { true }

        coVerify(exactly = 0) { segmentManager.cleanUpSegments(any(), any()) }
        verify(exactly = 0) { notifier.notifyAudioExpiring(any(), any()) }
        assertEquals(now + RetentionPlan.RECORDING_CHECK_INTERVAL_MS, work.scheduledAt)
    }

    @Test
    fun `a due run after an unexpected stop prunes, posts one warning and moves on`() = runTest {
        val newestEnd = now - 61 * hour
        segments = listOf(segment("new", newestEnd))

        scheduler.runDue(now) { false }
        scheduler.runDue(now) { false }

        coVerify(exactly = 2) { segmentManager.cleanUpSegments(null, any()) }
        verify(exactly = 1) { notifier.notifyAudioExpiring(newestEnd, newestEnd + 72 * hour) }
        assertEquals(newestEnd + 72 * hour, work.scheduledAt)
    }

    @Test
    fun `a stop the user chose posts no warning`() = runTest {
        stopReason.value = RecordingStopReason.USER
        segments = listOf(segment("new", now - 61 * hour))

        scheduler.runDue(now) { false }

        verify(exactly = 0) { notifier.notifyAudioExpiring(any(), any()) }
    }

    @Test
    fun `the warning is not posted before it is due`() = runTest {
        segments = listOf(segment("new", now - 59 * hour))

        scheduler.runDue(now) { false }

        verify(exactly = 0) { notifier.notifyAudioExpiring(any(), any()) }
        assertEquals(now - 59 * hour + 60 * hour, work.scheduledAt)
    }

    @Test
    fun `no warning before the first recording or once it has been posted`() {
        val complete = listOf(segment("new", now - 61 * hour))

        assertNull(RetentionPlan.warnAt(complete, null, false))
        assertNull(RetentionPlan.warnAt(complete, RecordingStopReason.UNEXPECTED, true))
    }

    @Test
    fun `a buffer expiring minute by minute runs at most hourly`() = runTest {
        stopReason.value = RecordingStopReason.USER
        segments = listOf(segment("expiring", now - 72 * hour + minute))

        scheduler.runDue(now) { false }

        assertEquals(now + hour, work.scheduledAt)
    }

    @Test
    fun `the app's own reschedule never pushes a due run back`() = runTest {
        stopReason.value = RecordingStopReason.USER
        val overdue = segment("overdue", now - 73 * hour)
        segments = listOf(overdue)

        scheduler.reschedule(now) { false }

        // Due already: right away, not an hour from now.
        assertEquals(now, work.scheduledAt)
    }

    @Test
    fun `the banner shows audio expiring within 12 hours and not before`() {
        val soon = segment("soon", now - 61 * hour)
        val later = segment("later", now - 59 * hour)

        assertNull(RetentionPlan.expiringAudio(listOf(later), now))
        val expiring = RetentionPlan.expiringAudio(listOf(soon, later), now)
        assertEquals(ExpiringAudio(soon.startTime, soon.endTime, soon.endTime + 72 * hour), expiring)
    }
}
