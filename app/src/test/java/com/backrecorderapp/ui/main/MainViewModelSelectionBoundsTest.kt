package com.backrecorderapp.ui.main

import android.content.Context
import com.backrecorderapp.analytics.Analytics
import com.backrecorderapp.data.cloud.CloudSyncManager
import com.backrecorderapp.data.cloud.SavedRecordingUploader
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.segment.SegmentManager
import com.backrecorderapp.data.waveform.WaveformRepository
import com.backrecorderapp.diagnostics.NoOpCrashReporter
import com.backrecorderapp.domain.GateResult
import com.backrecorderapp.domain.SaveCoordinator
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
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The selection when the buffer's start moves under it, and the handles when it has no room (#243). */
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelSelectionBoundsTest {

    private val minute = 60_000L
    private val hour = 60 * minute

    private val firstStart = (System.currentTimeMillis() / minute) * minute - 2 * hour
    private val firstEnd = firstStart + 2 * minute
    private val secondStart = firstStart + 30 * minute
    private val secondEnd = secondStart + 10 * minute

    private val secondSession = session("b", secondStart, 10)
    private val segments = MutableStateFlow(session("a", firstStart, 2) + secondSession)
    private val isRunning = MutableStateFlow(false)
    private val liveWaveform = LiveWaveform()
    private val segmentManager = mockk<SegmentManager>(relaxed = true)
    private val subscriptionGate = mockk<SubscriptionGate>(relaxed = true)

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
    fun `a selection whose audio was discarded falls back to the default and its start handle still drags`() = runTest {
        val viewModel = openScreen()
        viewModel.updateSelectionStart(firstStart)
        viewModel.updateSelectionEnd(firstEnd)
        assertEquals(firstStart to firstEnd, viewModel.selection())

        segments.value = secondSession
        advanceUntilIdle()

        assertEquals(secondEnd - 5 * minute to secondEnd, viewModel.selection())
        viewModel.updateSelectionStart(secondStart)
        assertEquals(secondStart to secondEnd, viewModel.selection())
    }

    @Test
    fun `a selection that only lost its oldest audio keeps its end and starts at the buffer's new start`() = runTest {
        val viewModel = openScreen()
        viewModel.updateSelectionStart(firstStart)
        viewModel.updateSelectionEnd(secondStart + 5 * minute)

        segments.value = secondSession
        advanceUntilIdle()

        assertEquals(secondStart to secondStart + 5 * minute, viewModel.selection())
        viewModel.updateSelectionStart(secondStart + 2 * minute)
        assertEquals(secondStart + 2 * minute, viewModel.uiState.value.selectionStartTime)
    }

    @Test
    fun `a stopped selection past a discarded orphan at the tail falls back to the default and its end handle drags`() = runTest {
        segments.value = secondSession + segment("orphan", secondEnd, 0L, isComplete = false)
        val viewModel = openScreen()
        assertTrue(viewModel.uiState.value.selectionStartTime > secondEnd)

        segments.value = secondSession
        advanceUntilIdle()

        assertEquals(secondEnd - 5 * minute to secondEnd, viewModel.selection())
        viewModel.updateSelectionEnd(secondEnd - 2 * minute)
        assertEquals(secondEnd - 2 * minute, viewModel.uiState.value.selectionEndTime)
    }

    @Test
    fun `a selection following the live edge keeps following when the oldest audio is pruned`() = runTest {
        segments.value = segments.value +
            segment("live", System.currentTimeMillis() - 3 * minute, 0L, isComplete = false)
        isRunning.value = true
        val viewModel = openScreen()
        viewModel.selectLastDuration(15 * minute)
        assertTrue(viewModel.uiState.value.selectionStartTime < secondStart)

        segments.value = segments.value.drop(2)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(secondStart, state.selectionStartTime)
        assertTrue(state.selectionEndTime >= state.bufferEndTime)
        assertTrue(state.selectionFollowsLive)
    }

    @Test
    fun `a prune while a save holds its claim leaves the selection to the save, then fits it once the claim is released`() = runTest {
        val preflight = CompletableDeferred<List<SegmentEntity>>()
        coEvery { segmentManager.getSegmentsInRange(any(), any()) } coAnswers { preflight.await() }
        val viewModel = openScreen()
        viewModel.updateSelectionStart(firstStart)
        viewModel.updateSelectionEnd(firstEnd)
        viewModel.requestSave()

        segments.value = secondSession
        advanceUntilIdle()
        assertEquals(firstStart to firstEnd, viewModel.selection())

        preflight.complete(emptyList())
        advanceUntilIdle()
        assertEquals(secondEnd - 5 * minute to secondEnd, viewModel.selection())
    }

    @Test
    fun `a prune while the picker is open is fitted once the picker hands the save over`() = runTest {
        coEvery { segmentManager.getSegmentsInRange(any(), any()) } returns session("a", firstStart, 2)
        coEvery { subscriptionGate.checkSaveAccess(any(), any()) } returns GateResult.Allowed
        val viewModel = openScreen()
        viewModel.updateSelectionStart(firstStart)
        viewModel.updateSelectionEnd(firstEnd)
        viewModel.requestSave()
        assertTrue(viewModel.uiState.value.launchSavePicker)

        segments.value = secondSession
        advanceUntilIdle()
        assertEquals(firstStart to firstEnd, viewModel.selection())

        viewModel.saveRecording(mockk(relaxed = true))
        advanceUntilIdle()
        assertEquals(secondEnd - 5 * minute to secondEnd, viewModel.selection())
    }

    @Test
    fun `the default a pruned selection falls back to keeps its five minutes as it follows the live edge`() = runTest {
        segments.value = segments.value +
            segment("live", System.currentTimeMillis() - 3 * minute, 0L, isComplete = false)
        isRunning.value = true
        val viewModel = openScreen()
        viewModel.updateSelectionStart(firstStart)
        viewModel.updateSelectionEnd(firstEnd)

        segments.value = segments.value.drop(2)
        advanceUntilIdle()
        liveWaveform.publish("live", listOf(0.5f))
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.selectionFollowsLive)
        val recorded = state.timeline.recordedBetween(state.selectionStartTime, state.selectionEndTime)
        assertTrue("recorded $recorded ms", recorded in 5 * minute - 1_000..5 * minute + 1_000)
    }

    @Test
    fun `dragging either handle on a buffer under a minute long leaves the selection alone`() = runTest {
        val start = System.currentTimeMillis() - 30_000
        segments.value = listOf(segment("live", start, 0L, isComplete = false))
        isRunning.value = true
        val viewModel = openScreen()
        val before = viewModel.selection()

        viewModel.updateSelectionStart(start - minute)
        viewModel.updateSelectionEnd(start + 2 * minute)

        assertEquals(before, viewModel.selection())
    }

    private fun MainViewModel.selection() = uiState.value.selectionStartTime to uiState.value.selectionEndTime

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
            subscriptionGate,
            analytics,
            NoOpCrashReporter,
            liveWaveform,
            ExpiringAudioRequest(),
            ResumeRecordingRequest()
        )
    }
}
