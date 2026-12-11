package com.backrecorderapp.ui.main

import android.content.Context
import com.backrecorderapp.analytics.Analytics
import com.backrecorderapp.data.cloud.CloudSyncManager
import com.backrecorderapp.data.cloud.SavedRecordingUploader
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.segment.SegmentManager
import com.backrecorderapp.data.waveform.WaveformRepository
import com.backrecorderapp.diagnostics.NoOpCrashReporter
import com.backrecorderapp.domain.SaveCoordinator
import com.backrecorderapp.service.LiveWaveform
import com.backrecorderapp.service.RecordingService
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelWaveformTest {

    private val completed = segment("done", startTime = 1_000L, endTime = 61_000L, isComplete = true)
    private val open = segment("open", startTime = 61_000L, endTime = 0L, isComplete = false)
    private val completedAmplitudes = floatArrayOf(0.1f, 0.2f)

    private val segments = MutableStateFlow(listOf(completed, open))
    private val isRunning = MutableStateFlow(true)
    private val liveWaveform = LiveWaveform()

    private lateinit var waveformRepository: WaveformRepository

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkObject(RecordingService.Companion)
        every { RecordingService.isRunning } returns isRunning

        waveformRepository = mockk()
        every { waveformRepository.loadAmplitudes(any()) } answers {
            if (firstArg<java.io.File>().name == "done.bin") completedAmplitudes else floatArrayOf()
        }
    }

    @After
    fun tearDown() {
        unmockkObject(RecordingService.Companion)
        Dispatchers.resetMain()
    }

    @Test
    fun `the minute being recorded is drawn from the live amplitudes (issue 173)`() = runTest {
        val viewModel = openScreen()
        advanceUntilIdle()
        assertArrayEquals(completedAmplitudes, viewModel.uiState.value.waveformData, 0f)

        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()
        assertArrayEquals(floatArrayOf(0.1f, 0.2f, 0.5f), viewModel.uiState.value.waveformData, 0f)

        liveWaveform.publish("open", listOf(0.5f, 0.6f))
        advanceUntilIdle()
        assertArrayEquals(
            floatArrayOf(0.1f, 0.2f, 0.5f, 0.6f),
            viewModel.uiState.value.waveformData,
            0f
        )
    }

    @Test
    fun `live amplitudes replace their segment's file rather than adding to it (issue 173)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("done", listOf(0.1f, 0.2f))
        advanceUntilIdle()

        assertArrayEquals(completedAmplitudes, viewModel.uiState.value.waveformData, 0f)
    }

    @Test
    fun `live amplitudes for a segment no longer in the buffer are not drawn (issue 173)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("discarded", listOf(0.9f))
        advanceUntilIdle()

        assertArrayEquals(completedAmplitudes, viewModel.uiState.value.waveformData, 0f)
    }

    @Test
    fun `a live tick moves the buffer's right edge and a selection ending on it (issue 173)`() = runTest {
        val viewModel = openScreen()
        advanceUntilIdle()
        val first = viewModel.uiState.value
        assertEquals(first.bufferEndTime, first.selectionEndTime)

        waitForClockPast(viewModel.uiState.value.bufferEndTime)
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()

        val next = viewModel.uiState.value
        assertTrue(next.bufferEndTime > first.bufferEndTime)
        assertEquals(next.bufferEndTime, next.selectionEndTime)
    }

    @Test
    fun `a selection ending before the edge stays where the user put it (issue 173)`() = runTest {
        val viewModel = openScreen()
        advanceUntilIdle()
        viewModel.updateSelectionEnd(0.5f)
        val chosenEnd = viewModel.uiState.value.selectionEndTime
        assertTrue(chosenEnd < viewModel.uiState.value.bufferEndTime)

        waitForClockPast(viewModel.uiState.value.bufferEndTime)
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()

        assertEquals(chosenEnd, viewModel.uiState.value.selectionEndTime)
    }

    @Test
    fun `a selection left at a stopped buffer's end is not dragged into the next session (issue 173)`() = runTest {
        isRunning.value = false
        segments.value = listOf(completed)
        val viewModel = openScreen()
        advanceUntilIdle()
        val stoppedEnd = viewModel.uiState.value.selectionEndTime
        assertEquals(completed.endTime, stoppedEnd)

        // The service's order on start: running first, the open row a moment later.
        isRunning.value = true
        advanceUntilIdle()
        segments.value = listOf(completed, open)
        advanceUntilIdle()
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()
        waitForClockPast(viewModel.uiState.value.bufferEndTime)
        liveWaveform.publish("open", listOf(0.5f, 0.6f))
        advanceUntilIdle()

        assertEquals(stoppedEnd, viewModel.uiState.value.selectionEndTime)
    }

    @Test
    fun `stopping snaps a selection following the edge to the segment's real end (issue 173)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()
        assertEquals(viewModel.uiState.value.bufferEndTime, viewModel.uiState.value.selectionEndTime)

        waitForClockPast(viewModel.uiState.value.bufferEndTime)
        isRunning.value = false
        advanceUntilIdle()
        val lastLiveEdge = viewModel.uiState.value.bufferEndTime
        // Stamped on the service's thread, so it can precede the view model's last clock read.
        val finalizedEnd = lastLiveEdge - 5L
        segments.value = listOf(
            completed,
            open.copy(endTime = finalizedEnd, durationMs = finalizedEnd - open.startTime, isComplete = true)
        )
        advanceUntilIdle()

        assertEquals(finalizedEnd, viewModel.uiState.value.bufferEndTime)
        assertEquals(finalizedEnd, viewModel.uiState.value.selectionEndTime)
    }

    @Test
    fun `a live row left open by a failed close does not carry the follow into the next session (issue 173)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()

        isRunning.value = false
        advanceUntilIdle()
        val stoppedEnd = viewModel.uiState.value.selectionEndTime

        waitForClockPast(stoppedEnd)
        isRunning.value = true
        advanceUntilIdle()
        segments.value = listOf(completed, open, segment("next", stoppedEnd, 0L, isComplete = false))
        liveWaveform.publish("next", listOf(0.7f))
        advanceUntilIdle()

        assertEquals(stoppedEnd, viewModel.uiState.value.selectionEndTime)
    }

    @Test
    fun `a selection keeps following the edge across a rotation's in-between emission (issue 173)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()

        val openEnd = System.currentTimeMillis()
        val closedOpen = open.copy(endTime = openEnd, durationMs = openEnd - open.startTime, isComplete = true)
        segments.value = listOf(completed, closedOpen)
        advanceUntilIdle()
        waitForClockPast(viewModel.uiState.value.bufferEndTime)
        segments.value = listOf(completed, closedOpen, segment("next", openEnd, 0L, isComplete = false))
        liveWaveform.publish("next", listOf(0.7f))
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.bufferEndTime > openEnd)
        assertEquals(state.bufferEndTime, state.selectionEndTime)
    }

    @Test
    fun `a rotation draws each minute exactly once, with no blank before Room re-emits (issue 173)`() = runTest {
        val first = floatArrayOf(0.3f, 0.4f)
        // One sample more than the last live publish, so the assertion can tell the file from it.
        val firstFile = floatArrayOf(0.3f, 0.4f, 0.5f)
        val next = floatArrayOf(0.7f)
        val firstSegment = segment("first", startTime = 1_000L, endTime = 0L, isComplete = false)
        val nextSegment = segment("next", startTime = 61_000L, endTime = 0L, isComplete = false)
        var firstFileWritten = false
        every { waveformRepository.loadAmplitudes(any()) } answers {
            if (firstArg<java.io.File>().name == "first.bin" && firstFileWritten) firstFile else floatArrayOf()
        }
        segments.value = listOf(firstSegment)
        val viewModel = openScreen()
        liveWaveform.publish("first", first.toList())
        advanceUntilIdle()
        assertArrayEquals(first, viewModel.uiState.value.waveformData, 0f)

        // The service's order: file written, row finalized, next row inserted, next id published —
        // with Room's re-emission arriving only after the publish.
        firstFileWritten = true
        liveWaveform.publish("next", next.toList())
        advanceUntilIdle()
        assertArrayEquals(first, viewModel.uiState.value.waveformData, 0f)

        segments.value = listOf(
            firstSegment.copy(endTime = 61_000L, durationMs = 60_000L, isComplete = true),
            nextSegment
        )
        advanceUntilIdle()
        assertArrayEquals(floatArrayOf(0.3f, 0.4f, 0.5f, 0.7f), viewModel.uiState.value.waveformData, 0f)
    }

    @Test
    fun `waveform files are read per segment emission, not per live tick (issue 173)`() = runTest {
        openScreen()
        repeat(5) { liveWaveform.publish("open", List(it + 1) { 0.5f }) }
        advanceUntilIdle()

        verify(exactly = segments.value.size) { waveformRepository.loadAmplitudes(any()) }
    }

    @Test
    fun `the live waveform is not followed while the screen is stopped (issue 173)`() = runTest {
        val viewModel = buildViewModel()
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()

        assertArrayEquals(completedAmplitudes, viewModel.uiState.value.waveformData, 0f)
    }

    /** What `MainScreen` does while STARTED. */
    private fun TestScope.openScreen(): MainViewModel =
        buildViewModel().also { viewModel ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                viewModel.collectLiveWaveform()
            }
        }

    /** The open segment's edge is the wall clock, whose resolution is ~15 ms on Windows. */
    private fun waitForClockPast(time: Long) {
        while (System.currentTimeMillis() <= time) Thread.sleep(1)
    }

    private fun buildViewModel(): MainViewModel {
        val context = mockk<Context>(relaxed = true)
        val segmentManager = mockk<SegmentManager>(relaxed = true)
        every { segmentManager.getAllSegments() } returns segments
        val cloudSyncManager = mockk<CloudSyncManager>(relaxed = true)
        every { cloudSyncManager.recoveryMessage } returns MutableStateFlow(null)
        val uploader = mockk<SavedRecordingUploader>(relaxed = true)
        every { uploader.uploadFailures } returns MutableSharedFlow()
        val analytics = mockk<Analytics>(relaxed = true)
        return MainViewModel(
            context,
            segmentManager,
            waveformRepository,
            SaveCoordinator(
                context,
                mockk(relaxed = true),
                mockk(relaxed = true),
                NoOpCrashReporter,
                analytics,
                CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()),
                UnconfinedTestDispatcher()
            ),
            mockk(relaxed = true),
            cloudSyncManager,
            uploader,
            mockk(relaxed = true),
            mockk(relaxed = true),
            analytics,
            NoOpCrashReporter,
            liveWaveform
        )
    }

    private fun segment(id: String, startTime: Long, endTime: Long, isComplete: Boolean) =
        SegmentEntity(
            id = id,
            filePath = "$id.m4a",
            waveformPath = "$id.bin",
            startTime = startTime,
            endTime = endTime,
            durationMs = if (isComplete) endTime - startTime else 0L,
            isComplete = isComplete
        )
}
