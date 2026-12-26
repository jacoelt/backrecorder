package com.backrecorderapp.ui.main

import android.content.Context
import com.backrecorderapp.data.cloud.CloudSyncManager
import com.backrecorderapp.data.cloud.SavedRecordingUploader
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.segment.SegmentManager
import com.backrecorderapp.data.waveform.WaveformRepository
import com.backrecorderapp.diagnostics.NoOpCrashReporter
import com.backrecorderapp.domain.SaveCoordinator
import com.backrecorderapp.domain.SaveRecordingUseCase
import com.backrecorderapp.domain.SaveResult
import com.backrecorderapp.domain.GateResult
import com.backrecorderapp.domain.SubscriptionGate
import com.backrecorderapp.retention.ExpiringAudioRequest
import com.backrecorderapp.service.LiveWaveform
import com.backrecorderapp.service.RecordingService
import com.backrecorderapp.service.ResumeRecordingRequest
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelWaveformTest {

    private val completed = segment("done", startTime = 1_000L, endTime = 61_000L, isComplete = true)
    private val open = segment("open", startTime = 61_000L, endTime = 0L, isComplete = false)
    private val completedAmplitudes = floatArrayOf(0.1f, 0.2f)

    /** The open minute has no file and, before a live tick, nothing to draw but its width (#239). */
    private val completedThenSilentOpenMinute = floatArrayOf(0.1f, 0.2f, 0f)

    private val segments = MutableStateFlow(listOf(completed, open))
    private val isRunning = MutableStateFlow(true)
    private val liveWaveform = LiveWaveform()

    private lateinit var waveformRepository: WaveformRepository
    private val segmentManager = mockk<SegmentManager>(relaxed = true)
    private val subscriptionGate = mockk<SubscriptionGate>(relaxed = true)
    private val gatedRanges = mutableListOf<Pair<Long, Long>>()
    private val saveRecordingUseCase = mockk<SaveRecordingUseCase>()
    private val savedRanges = mutableListOf<Pair<Long, Long>>()

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkObject(RecordingService.Companion)
        every { RecordingService.isRunning } returns isRunning

        every { segmentManager.getAllSegments() } returns segments
        coEvery { segmentManager.getSegmentsInRange(any(), any()) } returns listOf(completed)
        coEvery { subscriptionGate.checkSaveAccess(any(), any()) } answers {
            gatedRanges += firstArg<Long>() to secondArg<Long>()
            GateResult.Allowed
        }
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } answers {
            savedRanges += firstArg<Long>() to secondArg<Long>()
            SaveResult.Success
        }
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
        assertArrayEquals(completedThenSilentOpenMinute, runs(viewModel.uiState.value.waveformData), 0f)

        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()
        assertArrayEquals(floatArrayOf(0.1f, 0.2f, 0.5f), runs(viewModel.uiState.value.waveformData), 0f)

        liveWaveform.publish("open", listOf(0.5f, 0.6f))
        advanceUntilIdle()
        assertArrayEquals(
            floatArrayOf(0.1f, 0.2f, 0.5f, 0.6f),
            runs(viewModel.uiState.value.waveformData),
            0f
        )
    }

    @Test
    fun `live amplitudes replace their segment's file rather than adding to it (issue 173)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("done", listOf(0.1f, 0.2f))
        advanceUntilIdle()

        assertArrayEquals(completedThenSilentOpenMinute, runs(viewModel.uiState.value.waveformData), 0f)
    }

    @Test
    fun `live amplitudes for a segment no longer in the buffer are not drawn (issue 173)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("discarded", listOf(0.9f))
        advanceUntilIdle()

        assertArrayEquals(completedThenSilentOpenMinute, runs(viewModel.uiState.value.waveformData), 0f)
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
        viewModel.updateSelectionEnd(viewModel.timeAtFraction(0.5))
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
        assertArrayEquals(first, runs(viewModel.uiState.value.waveformData), 0f)

        // The service's order: file written, row finalized, next row inserted, next id published —
        // with Room's re-emission arriving only after the publish.
        firstFileWritten = true
        liveWaveform.publish("next", next.toList())
        advanceUntilIdle()
        assertArrayEquals(first, runs(viewModel.uiState.value.waveformData), 0f)

        segments.value = listOf(
            firstSegment.copy(endTime = 61_000L, durationMs = 60_000L, isComplete = true),
            nextSegment
        )
        advanceUntilIdle()
        assertArrayEquals(floatArrayOf(0.3f, 0.4f, 0.5f, 0.7f), runs(viewModel.uiState.value.waveformData), 0f)
    }

    @Test
    fun `waveform files are read per segment emission, not per live tick (issue 173)`() = runTest {
        openScreen()
        repeat(5) { liveWaveform.publish("open", List(it + 1) { 0.5f }) }
        advanceUntilIdle()

        verify(exactly = segments.value.size) { waveformRepository.loadAmplitudes(any()) }
    }

    @Test
    fun `a rotation reads only the files it has not read yet (issue 178)`() = runTest {
        val partial = floatArrayOf(0.9f)
        val final = floatArrayOf(0.5f)
        every { waveformRepository.loadAmplitudes(match { it.name == "open.bin" }) } returnsMany
            listOf(partial, floatArrayOf(), final)
        val closed = open.copy(endTime = 121_000L, durationMs = 60_000L, isComplete = true)
        val next = segment("next", startTime = 121_000L, endTime = 0L, isComplete = false)
        val viewModel = openScreen()
        advanceUntilIdle()

        listOf(
            listOf(completed, closed, next),
            listOf(completed.copy(cloudUploaded = true), closed, next),
            listOf(completed.copy(cloudUploaded = true), closed.copy(cloudUploaded = true), next)
        ).forEach {
            segments.value = it
            advanceUntilIdle()
        }

        assertArrayEquals(floatArrayOf(0.1f, 0.2f, 0.5f, 0f), runs(viewModel.uiState.value.waveformData), 0f)
        verify(exactly = 1) { waveformRepository.loadAmplitudes(match { it.name == "done.bin" }) }
        // While open, closed but unreadable, and closed with its final file; the fourth emission reuses that one.
        verify(exactly = 3) { waveformRepository.loadAmplitudes(match { it.name == "open.bin" }) }
    }

    @Test
    fun `the buffer is shown while its waveform files are still being read off the caller's thread (issue 178)`() = runTest {
        val readerThreads = ConcurrentLinkedQueue<String>()
        val finishReading = CountDownLatch(1)
        every { waveformRepository.loadAmplitudes(any()) } answers {
            readerThreads += Thread.currentThread().name
            finishReading.await(2, TimeUnit.SECONDS)
            if (firstArg<java.io.File>().name == "done.bin") completedAmplitudes else floatArrayOf()
        }
        val ioThread = Executors.newSingleThreadExecutor { Thread(it, "waveform-io") }.asCoroutineDispatcher()
        try {
            val viewModel = buildViewModel(ioThread)
            waitUntil { viewModel.uiState.value.segments.isNotEmpty() }
            assertEquals(listOf(completed, open), viewModel.uiState.value.segments)
            assertTrue(viewModel.uiState.value.waveformData.all { it == 0f })

            finishReading.countDown()
            waitUntil { viewModel.uiState.value.waveformData.any { it != 0f } }
            assertArrayEquals(completedThenSilentOpenMinute, runs(viewModel.uiState.value.waveformData), 0f)
            assertTrue(readerThreads.all { it.startsWith("waveform-io") })
        } finally {
            finishReading.countDown()
            ioThread.close()
        }
    }

    @Test
    fun `a screen reopened while recording says so before any segment has loaded (issue 196)`() = runTest {
        every { segmentManager.getAllSegments() } returns MutableSharedFlow()

        assertTrue(buildViewModel().uiState.value.isRecording)
    }

    @Test
    fun `a rotation never blanks a waveform already drawn (issue 178)`() = runTest {
        val viewModel = openScreen()
        advanceUntilIdle()
        val frames = mutableListOf<FloatArray>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { frames += it.waveformData }
        }
        val framesBefore = frames.size

        segments.value = listOf(
            completed,
            open.copy(endTime = 121_000L, durationMs = 60_000L, isComplete = true),
            segment("next", startTime = 121_000L, endTime = 0L, isComplete = false)
        )
        advanceUntilIdle()

        assertTrue(frames.size > framesBefore)
        assertTrue(frames.none { frame -> frame.all { it == 0f } })
    }

    @Test
    fun `a picker answered before any segment has loaded does not save the whole buffer (issue 196)`() = runTest {
        every { segmentManager.getAllSegments() } returns MutableSharedFlow()

        buildViewModel().saveRecording(mockk(relaxed = true))
        advanceUntilIdle()

        assertEquals(0L to 0L, savedRanges.single())
    }

    @Test
    fun `the live waveform is not followed while the screen is stopped (issue 173)`() = runTest {
        val viewModel = buildViewModel()
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()

        assertArrayEquals(completedThenSilentOpenMinute, runs(viewModel.uiState.value.waveformData), 0f)
    }

    @Test
    fun `a following selection slides as a window and keeps its length (issue 197)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()
        viewModel.selectLastDuration(FIFTEEN_MINUTES)
        val presetEnd = viewModel.uiState.value.selectionEndTime

        moveLiveEdgeTo(presetEnd + 60_000L)
        advanceUntilIdle()
        moveLiveEdgeTo(presetEnd + 150_000L)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(presetEnd + 150_000L, state.selectionEndTime)
        assertEquals(FIFTEEN_MINUTES, state.selectionEndTime - state.selectionStartTime)
        assertTrue(state.selectionFollowsLive)
    }

    @Test
    fun `a free 15-minute preset left following for minutes is still inside the free window (issue 197)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()
        viewModel.selectLastDuration(FIFTEEN_MINUTES)
        val presetEnd = viewModel.uiState.value.selectionEndTime

        moveLiveEdgeTo(presetEnd + 150_000L)
        advanceUntilIdle()

        // The gate measures the start against the wall clock at save time, which is the live edge;
        // the test cannot move the clock, so it holds the start to the gate's rule at that edge.
        val state = viewModel.uiState.value
        val freeWindowStart = state.bufferEndTime - SubscriptionGate.FREE_SAVE_LIMIT_MS - 60_000L
        assertTrue(state.selectionStartTime >= freeWindowStart)
    }

    @Test
    fun `stopping snaps a following selection to the real end without changing its length (issue 197)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()
        viewModel.selectLastDuration(FIFTEEN_MINUTES)

        waitForClockPast(viewModel.uiState.value.selectionEndTime)
        isRunning.value = false
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.selectionFollowsLive)
        val finalizedEnd = viewModel.uiState.value.selectionEndTime - 5L
        segments.value = listOf(
            completed,
            open.copy(endTime = finalizedEnd, durationMs = finalizedEnd - open.startTime, isComplete = true)
        )
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(finalizedEnd, state.selectionEndTime)
        assertEquals(FIFTEEN_MINUTES, state.selectionEndTime - state.selectionStartTime)
        assertFalse(state.selectionFollowsLive)
    }

    @Test
    fun `dragging the end off the live edge stops the follow and its label (issue 197)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()
        viewModel.selectLastDuration(FIFTEEN_MINUTES)
        assertTrue(viewModel.uiState.value.selectionFollowsLive)

        viewModel.updateSelectionEnd(viewModel.timeAtFraction(0.5))
        val dragged = viewModel.uiState.value
        assertFalse(dragged.selectionFollowsLive)

        moveLiveEdgeTo(dragged.bufferEndTime + 60_000L)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(dragged.selectionStartTime, state.selectionStartTime)
        assertEquals(dragged.selectionEndTime, state.selectionEndTime)
        assertFalse(state.selectionFollowsLive)
    }

    @Test
    fun `dragging the start while following keeps the follow at the new length (issue 197)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()
        viewModel.selectLastDuration(FIFTEEN_MINUTES)
        val before = viewModel.uiState.value
        viewModel.updateSelectionStart(before.selectionEndTime - 8 * 60_000L)
        val dragged = viewModel.uiState.value
        val draggedLength = dragged.selectionEndTime - dragged.selectionStartTime
        assertTrue(draggedLength < FIFTEEN_MINUTES)
        assertTrue(dragged.selectionFollowsLive)

        moveLiveEdgeTo(dragged.selectionEndTime + 90_000L)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(dragged.selectionEndTime + 90_000L, state.selectionEndTime)
        assertEquals(draggedLength, state.selectionEndTime - state.selectionStartTime)
        assertTrue(state.selectionFollowsLive)
    }

    @Test
    fun `a preset longer than the buffer grows to its length before it slides (issue 197)`() = runTest {
        val sessionStart = System.currentTimeMillis() - 3 * 60_000L
        val young = segment("young", startTime = sessionStart, endTime = 0L, isComplete = false)
        segments.value = listOf(young)
        val viewModel = openScreen()
        liveWaveform.publish("young", listOf(0.5f))
        advanceUntilIdle()
        viewModel.selectLastDuration(FIFTEEN_MINUTES)
        val presetEnd = viewModel.uiState.value.selectionEndTime
        assertEquals(sessionStart, viewModel.uiState.value.selectionStartTime)

        val closedAt = { edge: Long -> young.copy(endTime = edge, durationMs = edge - sessionStart, isComplete = true) }
        segments.value = listOf(closedAt(presetEnd + 6 * 60_000L))
        advanceUntilIdle()
        assertEquals(sessionStart, viewModel.uiState.value.selectionStartTime)
        assertTrue(viewModel.uiState.value.selectionFollowsLive)

        val edge = sessionStart + FIFTEEN_MINUTES + 4 * 60_000L
        segments.value = listOf(closedAt(edge))
        advanceUntilIdle()
        val state = viewModel.uiState.value
        assertEquals(edge, state.selectionEndTime)
        assertEquals(edge - FIFTEEN_MINUTES, state.selectionStartTime)
    }

    @Test
    fun `a Select all tapped in the buffer's first minute grows to a minute before it slides (issue 197)`() = runTest {
        val sessionStart = System.currentTimeMillis() - 30_000L
        val young = segment("young", startTime = sessionStart, endTime = 0L, isComplete = false)
        segments.value = listOf(young)
        val viewModel = openScreen()
        liveWaveform.publish("young", listOf(0.5f))
        advanceUntilIdle()
        viewModel.selectWholeBuffer()

        val edge = sessionStart + 3 * 60_000L
        segments.value = listOf(young.copy(endTime = edge, durationMs = edge - sessionStart, isComplete = true))
        advanceUntilIdle()
        val state = viewModel.uiState.value
        assertEquals(edge, state.selectionEndTime)
        assertEquals(edge - 60_000L, state.selectionStartTime)

        viewModel.updateSelectionEnd(viewModel.timeAtFraction(1.0))
    }

    @Test
    fun `saving a following selection asks for the window at the moment of the save (issue 197)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()
        viewModel.selectLastDuration(FIFTEEN_MINUTES)
        val presetEnd = viewModel.uiState.value.selectionEndTime

        viewModel.requestSave()
        advanceUntilIdle()

        val (start, end) = gatedRanges.single()
        assertTrue(end >= presetEnd)
        assertEquals(FIFTEEN_MINUTES, end - start)
    }

    @Test
    fun `the picker's answer saves the window at that moment, not the stored start (issue 197)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()
        viewModel.selectLastDuration(FIFTEEN_MINUTES)
        val presetEnd = viewModel.uiState.value.selectionEndTime
        viewModel.requestSave()
        advanceUntilIdle()

        waitForClockPast(presetEnd + 20L)
        viewModel.saveRecording(mockk(relaxed = true))
        advanceUntilIdle()

        val (start, end) = savedRanges.single()
        assertTrue(end > presetEnd)
        assertEquals(FIFTEEN_MINUTES, end - start)
    }

    @Test
    fun `saving a selection that does not follow asks for the range on screen (issue 197)`() = runTest {
        val viewModel = openScreen()
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()
        viewModel.selectLastDuration(FIFTEEN_MINUTES)
        viewModel.updateSelectionEnd(viewModel.timeAtFraction(0.5))
        val state = viewModel.uiState.value

        viewModel.requestSave()
        advanceUntilIdle()

        assertEquals(state.selectionStartTime to state.selectionEndTime, gatedRanges.single())
    }

    @Test
    fun `a selection made while stopped is not shown as following (issue 197)`() = runTest {
        isRunning.value = false
        segments.value = listOf(completed)
        val viewModel = openScreen()
        advanceUntilIdle()
        viewModel.selectLastDuration(30_000L)

        assertFalse(viewModel.uiState.value.selectionFollowsLive)
    }

    /**
     * A rotation's in-between emission (every row complete, still recording) is the one edge a
     * test can place anywhere, including ahead of the wall clock.
     */
    private fun moveLiveEdgeTo(edge: Long) {
        segments.value = listOf(
            completed,
            open.copy(endTime = edge, durationMs = edge - open.startTime, isComplete = true)
        )
    }

    /** The moment a handle dragged [fraction] of the way across a buffer with no pause lands on. */
    private fun MainViewModel.timeAtFraction(fraction: Double): Long {
        val state = uiState.value
        return state.bufferStartTime + (fraction * (state.bufferEndTime - state.bufferStartTime)).toLong()
    }

    /**
     * Each segment is drawn as wide as the audio it holds (#239), so its amplitudes are stretched
     * to that width; collapsing repeats recovers the values a test can name.
     */
    private fun runs(waveform: FloatArray): FloatArray =
        waveform.filterIndexed { i, v -> i == 0 || waveform[i - 1] != v }.toFloatArray()

    /** What `MainScreen` does while STARTED. */
    private fun TestScope.openScreen(): MainViewModel =
        buildViewModel().also { viewModel ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                viewModel.collectLiveWaveform()
            }
        }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!condition()) {
            assertTrue("Timed out", System.currentTimeMillis() < deadline)
            Thread.sleep(5)
        }
    }

    /** The open segment's edge is the wall clock, whose resolution is ~15 ms on Windows. */
    private fun waitForClockPast(time: Long) {
        while (System.currentTimeMillis() <= time) Thread.sleep(1)
    }

    private fun buildViewModel(
        ioDispatcher: CoroutineDispatcher = UnconfinedTestDispatcher()
    ): MainViewModel {
        val context = mockk<Context>(relaxed = true)
        val cloudSyncManager = mockk<CloudSyncManager>(relaxed = true)
        every { cloudSyncManager.recoveryMessage } returns MutableStateFlow(null)
        val uploader = mockk<SavedRecordingUploader>(relaxed = true)
        every { uploader.uploadFailures } returns MutableSharedFlow()
        return MainViewModel(
            context,
            segmentManager,
            waveformRepository,
            SaveCoordinator(
                context,
                saveRecordingUseCase,
                mockk(relaxed = true),
                NoOpCrashReporter,
                CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()),
                UnconfinedTestDispatcher()
            ),
            mockk(relaxed = true),
            cloudSyncManager,
            uploader,
            mockk(relaxed = true),
            subscriptionGate,
            NoOpCrashReporter,
            liveWaveform,
            ExpiringAudioRequest(),
            ResumeRecordingRequest(),
            ioDispatcher
        )
    }

    private companion object {
        const val FIFTEEN_MINUTES = 15 * 60_000L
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
