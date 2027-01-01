package com.backrecorderapp.ui.main

import android.content.Context
import com.backrecorderapp.data.cloud.CloudSyncManager
import com.backrecorderapp.data.cloud.SavedRecordingUploader
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.segment.SegmentManager
import com.backrecorderapp.data.waveform.WaveformRepository
import com.backrecorderapp.diagnostics.NoOpCrashReporter
import com.backrecorderapp.domain.SaveCoordinator
import com.backrecorderapp.retention.ExpiringAudioRequest
import com.backrecorderapp.service.LiveWaveform
import com.backrecorderapp.service.RecordingService
import com.backrecorderapp.service.ResumeRecordingRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The selection on the gap-collapsed axis of #239: a buffer with a three-hour pause in it. */
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelGapTest {

    private val minute = 60_000L
    private val hour = 60 * minute

    /**
     * Snapped to a minute so the handle tests can reason in whole minutes, and placed so the
     * second session ends at most a minute ago: the live test resumes recording from there.
     */
    private val firstStart = (System.currentTimeMillis() / minute) * minute - 3 * hour - 30 * minute
    private val firstEnd = firstStart + 20 * minute
    private val secondStart = firstEnd + 3 * hour
    private val secondEnd = secondStart + 10 * minute

    private val segments = MutableStateFlow(session("a", firstStart, 20) + session("b", secondStart, 10))
    private val isRunning = MutableStateFlow(false)
    private val liveWaveform = LiveWaveform()
    private val expiringAudioRequest = ExpiringAudioRequest()
    private val segmentManager = mockk<SegmentManager>(relaxed = true)

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkObject(RecordingService.Companion)
        every { RecordingService.isRunning } returns isRunning
        every { segmentManager.getAllSegments() } returns segments
    }

    @After
    fun tearDown() {
        unmockkObject(RecordingService.Companion)
        Dispatchers.resetMain()
    }

    @Test
    fun `the default selection is the last five minutes of audio`() = runTest {
        val state = openScreen().uiState.value
        assertEquals(secondEnd - 5 * minute, state.selectionStartTime)
        assertEquals(secondEnd, state.selectionEndTime)
    }

    @Test
    fun `a preset counts recorded minutes, reaching back across the pause`() = runTest {
        val viewModel = openScreen()

        viewModel.selectLastDuration(15 * minute)

        val state = viewModel.uiState.value
        assertEquals(firstEnd - 5 * minute, state.selectionStartTime)
        assertEquals(15 * minute, state.timeline.recordedBetween(state.selectionStartTime, state.selectionEndTime))
        assertTrue(state.timeline.gapsWithin(state.selectionStartTime, state.selectionEndTime).isNotEmpty())
    }

    @Test
    fun `a start handle released in the pause moves to the session after it`() = runTest {
        val viewModel = openScreen()

        viewModel.updateSelectionStart(firstEnd + hour)

        assertEquals(secondStart, viewModel.uiState.value.selectionStartTime)
    }

    @Test
    fun `an end handle released in the pause moves to the session before it`() = runTest {
        val viewModel = openScreen()
        viewModel.selectWholeBuffer()

        viewModel.updateSelectionEnd(firstEnd + hour)

        assertEquals(firstEnd, viewModel.uiState.value.selectionEndTime)
    }

    @Test
    fun `minute snapping still applies on both sides of the pause`() = runTest {
        val viewModel = openScreen()
        viewModel.selectWholeBuffer()

        viewModel.updateSelectionStart(firstStart + 2 * minute + 30_000)
        viewModel.updateSelectionEnd(secondStart + 3 * minute + 1)

        assertEquals(firstStart + 2 * minute, viewModel.uiState.value.selectionStartTime)
        assertEquals(secondStart + 4 * minute, viewModel.uiState.value.selectionEndTime)
    }

    @Test
    fun `the end handle beside the start keeps a minute of audio when a pause is between them`() = runTest {
        segments.value = listOf(
            segment("a", firstStart, firstStart + 10 * minute + 20_000, isComplete = true),
            segment("b", secondStart, secondEnd, isComplete = true)
        )
        val viewModel = openScreen()
        viewModel.selectWholeBuffer()
        viewModel.updateSelectionStart(firstStart + 10 * minute + 10_000)

        viewModel.updateSelectionEnd(firstStart + 10 * minute + 20_000)

        val state = viewModel.uiState.value
        assertEquals(firstStart + 10 * minute, state.selectionStartTime)
        assertEquals(secondStart + 40_000, state.selectionEndTime)
        assertEquals(minute, state.timeline.recordedBetween(state.selectionStartTime, state.selectionEndTime))
    }

    @Test
    fun `the start handle beside the end keeps a minute of audio when a pause is between them`() = runTest {
        segments.value = session("a", firstStart, 20) +
            segment("b", secondStart, secondStart + 20_000, isComplete = true)
        val viewModel = openScreen()
        viewModel.selectWholeBuffer()

        viewModel.updateSelectionStart(secondStart)

        val state = viewModel.uiState.value
        assertEquals(firstEnd - 40_000, state.selectionStartTime)
        assertEquals(secondStart + 20_000, state.selectionEndTime)
        assertEquals(minute, state.timeline.recordedBetween(state.selectionStartTime, state.selectionEndTime))
    }

    @Test
    fun `a handle dropped on the edge of a session it selects nothing of moves across the pause`() = runTest {
        val viewModel = openScreen()
        viewModel.selectWholeBuffer()
        viewModel.updateSelectionStart(firstEnd)
        assertEquals(secondStart, viewModel.uiState.value.selectionStartTime)

        viewModel.selectWholeBuffer()
        viewModel.updateSelectionEnd(secondStart)
        assertEquals(firstEnd, viewModel.uiState.value.selectionEndTime)
    }

    @Test
    fun `the handles stay put when the whole buffer holds under a minute of audio around a pause`() = runTest {
        segments.value = listOf(
            segment("a", firstStart, firstStart + 20_000, isComplete = true),
            segment("b", secondStart, secondStart + 20_000, isComplete = true)
        )
        val viewModel = openScreen()
        viewModel.selectWholeBuffer()

        viewModel.updateSelectionStart(secondStart)
        viewModel.updateSelectionEnd(firstStart)

        assertEquals(firstStart, viewModel.uiState.value.selectionStartTime)
        assertEquals(secondStart + 20_000, viewModel.uiState.value.selectionEndTime)
    }

    @Test
    fun `the end handle moves inwards from the whole buffer with the start untouched`() = runTest {
        val viewModel = openScreen()
        viewModel.selectWholeBuffer()

        viewModel.updateSelectionEnd(firstStart + 10 * minute)

        assertEquals(firstStart, viewModel.uiState.value.selectionStartTime)
        assertEquals(firstStart + 10 * minute, viewModel.uiState.value.selectionEndTime)
    }

    @Test
    fun `a following window slides across the pause and keeps its recorded length`() = runTest {
        // Recording again after the pause: a live edge for the window to follow.
        val live = segment("live", secondEnd, 0L, isComplete = false)
        segments.value = segments.value + live
        isRunning.value = true
        val viewModel = openScreen()
        liveWaveform.publish("live", listOf(0.5f))
        advanceUntilIdle()
        viewModel.selectLastDuration(15 * minute)
        assertTrue(viewModel.uiState.value.selectionFollowsLive)

        // A rotation's in-between emission moves the edge four minutes on.
        val edge = secondEnd + 4 * minute
        segments.value = segments.value.dropLast(1) +
            live.copy(endTime = edge, durationMs = edge - secondEnd, isComplete = true)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(edge, state.selectionEndTime)
        assertEquals(15 * minute, state.timeline.recordedBetween(state.selectionStartTime, state.selectionEndTime))
        assertEquals(firstEnd - minute, state.selectionStartTime)

        // One more minute and the window's start reaches the pause: it jumps it, never resting inside.
        val later = edge + minute
        segments.value = segments.value.dropLast(1) +
            live.copy(endTime = later, durationMs = later - secondEnd, isComplete = true)
        advanceUntilIdle()
        assertEquals(secondStart, viewModel.uiState.value.selectionStartTime)
    }

    @Test
    fun `a start dragged to the live edge just after a pause keeps a minute and follows across it`() = runTest {
        val liveStart = System.currentTimeMillis() - 20_000
        val live = segment("live", liveStart, 0L, isComplete = false)
        segments.value = session("a", firstStart, 20) + live
        isRunning.value = true
        val viewModel = openScreen()
        liveWaveform.publish("live", listOf(0.5f))
        advanceUntilIdle()
        viewModel.selectWholeBuffer()

        viewModel.updateSelectionStart(viewModel.uiState.value.bufferEndTime)

        val dragged = viewModel.uiState.value
        val liveAudio = dragged.selectionEndTime - liveStart
        assertEquals(firstEnd - (minute - liveAudio), dragged.selectionStartTime)
        assertTrue(dragged.selectionFollowsLive)

        // The edge is moved by closing the row, as a rotation's in-between emission does.
        fun moveEdgeTo(liveMs: Long) {
            segments.value = segments.value.dropLast(1) +
                live.copy(endTime = liveStart + liveMs, durationMs = liveMs, isComplete = true)
            advanceUntilIdle()
        }

        moveEdgeTo(liveMs = minute - 1_000)
        assertEquals(firstEnd - 1_000, viewModel.uiState.value.selectionStartTime)

        moveEdgeTo(liveMs = minute)
        val following = viewModel.uiState.value
        assertEquals(liveStart, following.selectionStartTime)
        assertEquals(liveStart + minute, following.selectionEndTime)
        assertTrue(following.selectionFollowsLive)
    }

    @Test
    fun `the expiry banner appears inside the last 12 hours and Select it selects exactly that audio`() = runTest {
        val old = session("old", System.currentTimeMillis() - 65 * hour, 30)
        segments.value = old + session("recent", System.currentTimeMillis() - 2 * hour, 10)
        val viewModel = openScreen()

        val expiring = viewModel.uiState.value.expiringAudio
        assertNotNull(expiring)
        assertEquals(old.first().startTime, expiring!!.start)
        assertEquals(old.last().endTime, expiring.end)

        viewModel.selectExpiringAudio()
        assertEquals(old.first().startTime, viewModel.uiState.value.selectionStartTime)
        assertEquals(old.last().endTime, viewModel.uiState.value.selectionEndTime)
    }

    @Test
    fun `no banner for audio further than 12 hours from deletion, or while recording`() = runTest {
        val viewModel = openScreen()
        assertNull(viewModel.uiState.value.expiringAudio)

        segments.value = session("old", System.currentTimeMillis() - 65 * hour, 5)
        isRunning.value = true
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.expiringAudio)
    }

    @Test
    fun `a tap on the expiry warning selects the expiring audio once the buffer is loaded`() = runTest {
        val old = session("old", System.currentTimeMillis() - 65 * hour, 30)
        segments.value = old
        expiringAudioRequest.request()

        val viewModel = openScreen()

        assertEquals(old.first().startTime, viewModel.uiState.value.selectionStartTime)
        assertEquals(false, expiringAudioRequest.pending.value)
    }

    private fun session(prefix: String, start: Long, minutes: Int) =
        (0 until minutes).map { segment("$prefix$it", start + it * minute, start + (it + 1) * minute, true) }

    private fun segment(id: String, startTime: Long, endTime: Long, isComplete: Boolean) = SegmentEntity(
        id = id,
        filePath = "$id.m4a",
        waveformPath = "$id.bin",
        startTime = startTime,
        endTime = endTime,
        durationMs = if (isComplete) endTime - startTime else 0L,
        isComplete = isComplete
    )

    private fun TestScope.openScreen(): MainViewModel = buildViewModel().also { viewModel ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.collectLiveWaveform() }
    }

    private fun buildViewModel(): MainViewModel {
        val context = mockk<Context>(relaxed = true)
        val cloudSyncManager = mockk<CloudSyncManager>(relaxed = true)
        every { cloudSyncManager.recoveryMessage } returns MutableStateFlow(null)
        val uploader = mockk<SavedRecordingUploader>(relaxed = true)
        every { uploader.uploadFailures } returns MutableSharedFlow()
        val waveformRepository = mockk<WaveformRepository>()
        every { waveformRepository.loadAmplitudes(any()) } returns floatArrayOf(0.1f)
        return MainViewModel(
            context,
            segmentManager,
            waveformRepository,
            SaveCoordinator(
                context,
                mockk(relaxed = true),
                mockk(relaxed = true),
                NoOpCrashReporter,
                CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()),
                UnconfinedTestDispatcher()
            ),
            mockk(relaxed = true),
            cloudSyncManager,
            uploader,
            mockk(relaxed = true),
            mockk(relaxed = true),
            NoOpCrashReporter,
            liveWaveform,
            expiringAudioRequest,
            ResumeRecordingRequest(),
            UnconfinedTestDispatcher()
        )
    }
}
