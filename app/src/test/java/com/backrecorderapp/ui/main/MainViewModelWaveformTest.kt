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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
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
        val viewModel = buildViewModel()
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
        val viewModel = buildViewModel()
        liveWaveform.publish("done", listOf(0.1f, 0.2f))
        advanceUntilIdle()

        assertArrayEquals(completedAmplitudes, viewModel.uiState.value.waveformData, 0f)
    }

    @Test
    fun `live amplitudes for a segment no longer in the buffer are not drawn (issue 173)`() = runTest {
        val viewModel = buildViewModel()
        liveWaveform.publish("discarded", listOf(0.9f))
        advanceUntilIdle()

        assertArrayEquals(completedAmplitudes, viewModel.uiState.value.waveformData, 0f)
    }

    @Test
    fun `a live tick moves the buffer's right edge and a selection ending on it (issue 173)`() = runTest {
        val viewModel = buildViewModel()
        advanceUntilIdle()
        val first = viewModel.uiState.value
        assertEquals(first.bufferEndTime, first.selectionEndTime)

        Thread.sleep(5)
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()

        val next = viewModel.uiState.value
        assertTrue(next.bufferEndTime > first.bufferEndTime)
        assertEquals(next.bufferEndTime, next.selectionEndTime)
    }

    @Test
    fun `a selection ending before the edge stays where the user put it (issue 173)`() = runTest {
        val viewModel = buildViewModel()
        advanceUntilIdle()
        viewModel.updateSelectionEnd(0.5f)
        val chosenEnd = viewModel.uiState.value.selectionEndTime
        assertTrue(chosenEnd < viewModel.uiState.value.bufferEndTime)

        Thread.sleep(5)
        liveWaveform.publish("open", listOf(0.5f))
        advanceUntilIdle()

        assertEquals(chosenEnd, viewModel.uiState.value.selectionEndTime)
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
