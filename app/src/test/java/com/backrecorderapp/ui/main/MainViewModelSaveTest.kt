package com.backrecorderapp.ui.main

import com.backrecorderapp.analytics.Analytics
import com.backrecorderapp.diagnostics.CrashReporter
import com.backrecorderapp.diagnostics.NoOpCrashReporter

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.backrecorderapp.data.billing.BillingRepository
import com.backrecorderapp.data.cloud.CloudSyncManager
import com.backrecorderapp.data.cloud.SavedRecordingUploader
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.segment.SegmentManager
import com.backrecorderapp.data.waveform.WaveformRepository
import com.backrecorderapp.domain.BlockReason
import com.backrecorderapp.domain.GateResult
import com.backrecorderapp.domain.SaveCoordinator
import com.backrecorderapp.domain.SaveRecordingUseCase
import com.backrecorderapp.domain.SaveResult
import com.backrecorderapp.domain.SubscriptionGate
import com.backrecorderapp.notification.SaveFailureNotifier
import com.backrecorderapp.service.RecordingService
import com.backrecorderapp.retention.ExpiringAudioRequest
import com.backrecorderapp.service.LiveWaveform
import com.backrecorderapp.service.ResumeRecordingRequest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.Runs
import io.mockk.unmockkObject
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelSaveTest {

    private val analytics = mockk<Analytics>(relaxed = true)
    private val crashReporter = mockk<CrashReporter>(relaxed = true)

    private lateinit var context: Context
    private lateinit var contentResolver: ContentResolver
    private lateinit var segmentManager: SegmentManager
    private lateinit var waveformRepository: WaveformRepository
    private lateinit var saveRecordingUseCase: SaveRecordingUseCase
    private lateinit var failureNotifier: SaveFailureNotifier
    private lateinit var saveCoordinator: SaveCoordinator
    private lateinit var appPreferences: AppPreferences
    private lateinit var cloudSyncManager: CloudSyncManager
    private lateinit var savedRecordingUploader: SavedRecordingUploader
    private lateinit var uploadFailures: MutableSharedFlow<String>
    private lateinit var billingRepository: BillingRepository
    private lateinit var subscriptionGate: SubscriptionGate

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkStatic(Log::class)
        every { Log.e(any(), any<String>(), any()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0

        mockkStatic(DocumentsContract::class)
        every { DocumentsContract.deleteDocument(any(), any()) } returns true

        context = mockk(relaxed = true)
        contentResolver = mockk(relaxed = true)
        every { context.contentResolver } returns contentResolver

        segmentManager = mockk(relaxed = true)
        every { segmentManager.getAllSegments() } returns flowOf(emptyList())

        waveformRepository = mockk(relaxed = true)
        saveRecordingUseCase = mockk(relaxed = true)
        failureNotifier = mockk(relaxed = true)
        // One coordinator for every view model a test builds: it is a process-wide singleton, and
        // a relaunched screen sharing it with the one that left is the case this file is about.
        saveCoordinator = SaveCoordinator(
            context,
            saveRecordingUseCase,
            failureNotifier,
            NoOpCrashReporter,
            analytics,
            CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()),
            UnconfinedTestDispatcher()
        )
        appPreferences = mockk(relaxed = true)

        cloudSyncManager = mockk(relaxed = true)
        every { cloudSyncManager.recoveryMessage } returns MutableStateFlow(null)

        savedRecordingUploader = mockk(relaxed = true)
        uploadFailures = MutableSharedFlow(extraBufferCapacity = 8)
        every { savedRecordingUploader.uploadFailures } returns uploadFailures

        billingRepository = mockk(relaxed = true)
        subscriptionGate = mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        unmockkStatic(DocumentsContract::class)
        unmockkStatic(Log::class)
        Dispatchers.resetMain()
    }

    private fun buildViewModel(): MainViewModel = MainViewModel(
        context,
        segmentManager,
        waveformRepository,
        saveCoordinator,
        appPreferences,
        cloudSyncManager,
        savedRecordingUploader,
        billingRepository,
        subscriptionGate,
        analytics,
        crashReporter,
        LiveWaveform(),
        ExpiringAudioRequest(),
        ResumeRecordingRequest()
    )

    /** A screen the test can leave for good: clearing the store is what runs `onCleared`. */
    private fun screen(store: ViewModelStore): MainViewModel =
        ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = buildViewModel() as T
            }
        )[MainViewModel::class.java]

    /** What `MainScreen` does while STARTED; cancelling the job is the screen going to Home. */
    private fun TestScope.startCollecting(viewModel: MainViewModel): Job =
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.collectSaveOutcomes()
        }

    private fun TestScope.openScreen(): MainViewModel =
        buildViewModel().also { startCollecting(it) }

    private fun givenSaveablePickerFlow() {
        coEvery { segmentManager.getSegmentsInRange(any(), any()) } returns listOf(mockk<SegmentEntity>(relaxed = true))
        coEvery { subscriptionGate.checkSaveAccess(any(), any()) } returns GateResult.Allowed
    }

    @Test
    fun `an upload failure reaches the screen and clears when dismissed (issue 84)`() = runTest {
        val viewModel = buildViewModel()
        advanceUntilIdle()

        uploadFailures.emit("first failure")
        advanceUntilIdle()
        assertEquals("first failure", viewModel.uiState.value.cloudUploadError?.text)

        viewModel.dismissCloudUploadError()
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.cloudUploadError)
    }

    /**
     * Two failures must be shown one after the other, not collapsed: the second arriving while
     * the first snackbar is still up would otherwise overwrite a message the user never read.
     */
    @Test
    fun `a second upload failure waits for the first to be dismissed (issue 84)`() = runTest {
        val viewModel = buildViewModel()
        advanceUntilIdle()

        uploadFailures.emit("first failure")
        uploadFailures.emit("second failure")
        advanceUntilIdle()
        assertEquals("first failure", viewModel.uiState.value.cloudUploadError?.text)

        viewModel.dismissCloudUploadError()
        advanceUntilIdle()
        assertEquals("second failure", viewModel.uiState.value.cloudUploadError?.text)
    }

    /**
     * The reason `UploadError` carries an id at all. Two failures naming the same recording are
     * the same string; without a distinguishing id the screen's `LaunchedEffect` key would not
     * change, the second snackbar would never show, and the collector waiting on its dismissal
     * would park for good.
     */
    @Test
    fun `two failures with identical text are distinguishable to the screen (issue 84)`() =
        runTest {
            val viewModel = buildViewModel()
            advanceUntilIdle()

            uploadFailures.emit("same text")
            advanceUntilIdle()
            val first = viewModel.uiState.value.cloudUploadError

            viewModel.dismissCloudUploadError()
            advanceUntilIdle()
            uploadFailures.emit("same text")
            advanceUntilIdle()
            val second = viewModel.uiState.value.cloudUploadError

            assertEquals("same text", second?.text)
            assertNotEquals("the two must not compare equal", first, second)
        }

    @Test
    fun `requestSave with no segments in range shows error and skips picker (issue 23)`() = runTest {
        coEvery { segmentManager.getSegmentsInRange(any(), any()) } returns emptyList()

        val viewModel = buildViewModel()
        viewModel.requestSave()
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse("picker must not launch when range is empty", state.launchSavePicker)
        assertFalse(state.showUpgradeDialog)
        assertNotNull("error message must be shown", state.errorMessage)
        // Subscription gate must not be consulted — we never even get that far.
        coVerify(exactly = 0) { subscriptionGate.checkSaveAccess(any(), any()) }
        assertNotNull("a refused preflight must give the slot back", saveCoordinator.tryClaim())
    }

    @Test
    fun `requestSave with segments in range proceeds through subscription gate`() = runTest {
        givenSaveablePickerFlow()

        val viewModel = buildViewModel()
        viewModel.requestSave()
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.launchSavePicker)
        coVerify(exactly = 1) { subscriptionGate.checkSaveAccess(any(), any()) }
    }

    /**
     * The claim used to be taken only once the picker answered, so two taps both passed the guard,
     * both ran the preflight and each raised the picker - two `CreateDocument` sheets back to back.
     */
    @Test
    fun `a double tap on Save opens one picker (issue 111)`() = runTest {
        val gate = CompletableDeferred<GateResult>()
        coEvery { segmentManager.getSegmentsInRange(any(), any()) } returns listOf(mockk<SegmentEntity>(relaxed = true))
        coEvery { subscriptionGate.checkSaveAccess(any(), any()) } coAnswers { gate.await() }

        val viewModel = buildViewModel()
        viewModel.requestSave()
        viewModel.requestSave()
        gate.complete(GateResult.Allowed)
        advanceUntilIdle()

        coVerify(exactly = 1) { segmentManager.getSegmentsInRange(any(), any()) }
        coVerify(exactly = 1) { subscriptionGate.checkSaveAccess(any(), any()) }
    }

    /**
     * The defect the issue is named for. The save outlives its screen; a relaunched screen used to
     * read a fresh `saveInProgress = false` and start a second save over the first.
     */
    @Test
    fun `a relaunched screen will not start a save while the last screen's save runs (issue 111)`() =
        runTest {
            val firstSave = CompletableDeferred<SaveResult>()
            coEvery { saveRecordingUseCase.execute(any(), any(), any()) } coAnswers { firstSave.await() }
            givenSaveablePickerFlow()

            val firstStore = ViewModelStore()
            screen(firstStore).saveRecording(mockk())
            advanceUntilIdle()
            firstStore.clear()

            val relaunched = buildViewModel()
            advanceUntilIdle()
            assertTrue("the relaunched screen must render the running save", relaunched.uiState.value.saveInProgress)

            relaunched.requestSave()
            advanceUntilIdle()
            assertFalse(relaunched.uiState.value.launchSavePicker)
            coVerify(exactly = 0) { subscriptionGate.checkSaveAccess(any(), any()) }

            firstSave.complete(SaveResult.Success)
            advanceUntilIdle()
            coVerify(exactly = 1) { saveRecordingUseCase.execute(any(), any(), any()) }
            assertFalse(relaunched.uiState.value.saveInProgress)
        }

    /** The outcome used to land in the departed view model's state, which nothing collected. */
    @Test
    fun `a failure after the screen is gone is notified and shown on the next screen (issue 111)`() =
        runTest {
            val uri = mockk<Uri>()
            val save = CompletableDeferred<SaveResult>()
            coEvery { saveRecordingUseCase.execute(any(), any(), any()) } coAnswers { save.await() }

            val firstStore = ViewModelStore()
            val first = screen(firstStore)
            val collecting = startCollecting(first)
            first.saveRecording(uri)
            advanceUntilIdle()
            collecting.cancel()
            firstStore.clear()

            save.complete(SaveResult.Error("no data"))
            advanceUntilIdle()

            verify(exactly = 1) { failureNotifier.notifySaveFailed() }
            verify(exactly = 1) { DocumentsContract.deleteDocument(contentResolver, uri) }

            val next = openScreen()
            advanceUntilIdle()
            assertEquals("no data", next.uiState.value.errorMessage)
        }

    /**
     * Home keeps the view model alive, so a collector tied to its scope counted as "watching" and
     * a failure there was never notified - the commonest way of leaving mid-save.
     */
    @Test
    fun `a failure while the app is in the background is notified (issue 111)`() = runTest {
        val save = CompletableDeferred<SaveResult>()
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } coAnswers { save.await() }

        val viewModel = buildViewModel()
        val collecting = startCollecting(viewModel)
        viewModel.saveRecording(mockk())
        advanceUntilIdle()
        collecting.cancel()

        save.complete(SaveResult.Error("no data"))
        advanceUntilIdle()
        verify(exactly = 1) { failureNotifier.notifySaveFailed() }

        startCollecting(viewModel)
        advanceUntilIdle()
        assertEquals("no data", viewModel.uiState.value.errorMessage)
    }

    @Test
    fun `a success nobody watched is never notified and is shown on the next screen`() = runTest {
        val save = CompletableDeferred<SaveResult>()
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } coAnswers { save.await() }

        buildViewModel().saveRecording(mockk())
        save.complete(SaveResult.Success)
        advanceUntilIdle()

        verify(exactly = 0) { failureNotifier.notifySaveFailed() }
        assertEquals("Recording saved successfully", openScreen().uiState.value.successMessage)
    }

    @Test
    fun `an upgrade-required outcome nobody watched is not notified as a failure`() = runTest {
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } returns
            SaveResult.UpgradeRequired(BlockReason.SAVE_RANGE_EXCEEDS_FREE_LIMIT)

        buildViewModel().saveRecording(mockk())
        advanceUntilIdle()

        verify(exactly = 0) { failureNotifier.notifySaveFailed() }
    }

    /** The view model nulls its claim before handing it over, so only a direct call reaches this. */
    @Test
    fun `giving back a claim whose save has started keeps the slot held (issue 111)`() = runTest {
        val save = CompletableDeferred<SaveResult>()
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } coAnswers { save.await() }

        val claim = saveCoordinator.tryClaim()!!
        assertTrue(saveCoordinator.save(claim, 0L, 1L, mockk()))
        saveCoordinator.release(claim)

        assertNull(saveCoordinator.tryClaim())
        assertFalse("a started claim cannot start a second save", saveCoordinator.save(claim, 0L, 1L, mockk()))

        save.complete(SaveResult.Success)
        advanceUntilIdle()
        assertNotNull(saveCoordinator.tryClaim())
    }

    /** The slot belongs to one claim, not to "someone": a stale claim can neither free nor reuse it. */
    @Test
    fun `a finished claim cannot free or start a save in the next claim's slot (issue 111)`() = runTest {
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } returns SaveResult.Success

        val first = saveCoordinator.tryClaim()!!
        assertTrue(saveCoordinator.save(first, 0L, 1L, mockk()))
        advanceUntilIdle()

        val second = saveCoordinator.tryClaim()!!
        assertNull("an unstarted claim holds the slot, as it does across the picker", saveCoordinator.tryClaim())

        saveCoordinator.release(first)
        assertNull(saveCoordinator.tryClaim())
        assertFalse(saveCoordinator.save(first, 0L, 1L, mockk()))

        saveCoordinator.release(second)
        assertNotNull(saveCoordinator.tryClaim())
    }

    @Test
    fun `a notification that cannot be posted still leaves the failure for the next screen`() =
        runTest {
            every { failureNotifier.notifySaveFailed() } throws RuntimeException("no channel")
            coEvery { saveRecordingUseCase.execute(any(), any(), any()) } returns SaveResult.Error("no data")

            buildViewModel().saveRecording(mockk())
            advanceUntilIdle()

            assertEquals("no data", openScreen().uiState.value.errorMessage)
            assertNotNull(saveCoordinator.tryClaim())
        }

    @Test
    fun `a failure while the screen is open is shown there and not notified`() = runTest {
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } returns SaveResult.Error("no data")

        val viewModel = openScreen()
        viewModel.saveRecording(mockk())
        advanceUntilIdle()

        assertEquals("no data", viewModel.uiState.value.errorMessage)
        verify(exactly = 0) { failureNotifier.notifySaveFailed() }
    }

    @Test
    fun `the claim taken at the tap carries through the picker into the save (issue 111)`() = runTest {
        val uri = mockk<Uri>()
        givenSaveablePickerFlow()
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } returns SaveResult.Success

        val viewModel = openScreen()
        viewModel.requestSave()
        advanceUntilIdle()
        viewModel.onSavePickerLaunched()
        assertNull("the claim is held while the picker is open", saveCoordinator.tryClaim())

        val state = viewModel.uiState.value
        viewModel.saveRecording(uri)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            saveRecordingUseCase.execute(state.selectionStartTime, state.selectionEndTime, uri)
        }
        verify(exactly = 0) { DocumentsContract.deleteDocument(any(), any()) }
        assertEquals("Recording saved successfully", viewModel.uiState.value.successMessage)
    }

    @Test
    fun `a save the gate refuses gives the claim back (issue 111)`() = runTest {
        coEvery { segmentManager.getSegmentsInRange(any(), any()) } returns listOf(mockk<SegmentEntity>(relaxed = true))
        coEvery { subscriptionGate.checkSaveAccess(any(), any()) } returns
            GateResult.Blocked(BlockReason.SAVE_RANGE_EXCEEDS_FREE_LIMIT)

        val viewModel = buildViewModel()
        viewModel.requestSave()
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.showUpgradeDialog)
        assertFalse(viewModel.uiState.value.launchSavePicker)
        assertNotNull(saveCoordinator.tryClaim())
    }

    @Test
    fun `a picker that cannot open frees Save and reports it (issue 138)`() = runTest {
        givenSaveablePickerFlow()

        val viewModel = buildViewModel()
        viewModel.requestSave()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.launchSavePicker)

        viewModel.onSavePickerUnavailable()

        val state = viewModel.uiState.value
        assertFalse("a launch that threw must disarm the effect", state.launchSavePicker)
        assertEquals(
            "No app on this device can choose where to save the recording",
            state.errorMessage
        )

        viewModel.requestSave()
        advanceUntilIdle()
        assertTrue(
            "a later tap must re-arm the launch, which also proves the claim was given back",
            viewModel.uiState.value.launchSavePicker
        )
    }

    @Test
    fun `cancelling the picker frees Save for the next tap (issue 111)`() = runTest {
        givenSaveablePickerFlow()

        val viewModel = buildViewModel()
        viewModel.requestSave()
        advanceUntilIdle()
        viewModel.onSavePickerLaunched()
        viewModel.onSavePickerCancelled()

        viewModel.requestSave()
        advanceUntilIdle()
        coVerify(exactly = 2) { subscriptionGate.checkSaveAccess(any(), any()) }
    }

    /** A claim held for a picker that will never answer this instance must not outlive it. */
    @Test
    fun `leaving for good with a picker unanswered frees Save (issue 111)`() = runTest {
        givenSaveablePickerFlow()

        val store = ViewModelStore()
        screen(store).requestSave()
        advanceUntilIdle()
        store.clear()

        assertNotNull(saveCoordinator.tryClaim())
    }

    /**
     * Two concurrent saves each force a flush rotation of the live recording and race over the
     * cache temp files, so a picker result arriving while a save runs is refused.
     */
    @Test
    fun `refuses a second save while one is still in flight (issue 93)`() = runTest {
        val uri = mockk<Uri>()
        val firstSave = CompletableDeferred<SaveResult>()
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } coAnswers { firstSave.await() }

        val viewModel = openScreen()
        viewModel.saveRecording(uri)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.saveInProgress)

        viewModel.saveRecording(uri)
        advanceUntilIdle()

        firstSave.complete(SaveResult.Success)
        advanceUntilIdle()

        coVerify(exactly = 1) { saveRecordingUseCase.execute(any(), any(), any()) }
        verify(exactly = 0) { DocumentsContract.deleteDocument(any(), any()) }
        assertEquals("Recording saved successfully", viewModel.uiState.value.successMessage)
        assertFalse(viewModel.uiState.value.saveInProgress)
    }

    /**
     * The guard that matters: refusing before the picker opens is what costs nothing. A refusal
     * after it would leave the 0-byte file the picker had already created.
     */
    @Test
    fun `will not open the picker while a save is in flight (issue 93)`() = runTest {
        val firstSave = CompletableDeferred<SaveResult>()
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } coAnswers { firstSave.await() }

        val viewModel = buildViewModel()
        viewModel.saveRecording(mockk())
        advanceUntilIdle()

        viewModel.requestSave()
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.launchSavePicker)
        coVerify(exactly = 0) { subscriptionGate.checkSaveAccess(any(), any()) }

        firstSave.complete(SaveResult.Success)
        advanceUntilIdle()
    }

    /**
     * `getSegmentsInRange` and `checkSaveAccess` sit outside the use case's own `try`, so a Room
     * or DataStore failure escapes `execute`. A slot left held by that would make Save a
     * permanently disabled spinner for the life of the process.
     */
    @Test
    fun `clears the in-flight flag and cleans up when the save throws (issue 93)`() = runTest {
        val uri = mockk<Uri>()
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } throws IOException("boom")

        val viewModel = openScreen()
        viewModel.saveRecording(uri)
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.saveInProgress)
        assertEquals("Could not save the recording", viewModel.uiState.value.errorMessage)
        verify(exactly = 1) { DocumentsContract.deleteDocument(contentResolver, uri) }
        assertNotNull(saveCoordinator.tryClaim())
    }

    /**
     * The preflight's two calls reach Room and DataStore, and it ran in a bare `launch`: a throw
     * from either escaped the coroutine and killed the app before the picker was ever asked for
     * (issue 137).
     */
    @Test
    fun `a segment query that throws in the preflight is reported, not fatal (issue 137)`() =
        runTest {
            coEvery { segmentManager.getSegmentsInRange(any(), any()) } throws IOException("boom")

            val viewModel = buildViewModel()
            viewModel.requestSave()
            advanceUntilIdle()

            assertFalse(viewModel.uiState.value.launchSavePicker)
            assertEquals("Could not save the recording", viewModel.uiState.value.errorMessage)
            assertNotNull("a thrown preflight must give the slot back", saveCoordinator.tryClaim())
            verify(exactly = 1) { crashReporter.recordNonFatal(any(), "save_failed") }
        }

    @Test
    fun `a gate check that throws in the preflight is reported, not fatal (issue 137)`() = runTest {
        coEvery { segmentManager.getSegmentsInRange(any(), any()) } returns
            listOf(mockk<SegmentEntity>(relaxed = true))
        coEvery { subscriptionGate.checkSaveAccess(any(), any()) } throws IOException("boom")

        val viewModel = buildViewModel()
        viewModel.requestSave()
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.launchSavePicker)
        assertFalse(viewModel.uiState.value.showUpgradeDialog)
        assertEquals("Could not save the recording", viewModel.uiState.value.errorMessage)
        assertNotNull("a thrown preflight must give the slot back", saveCoordinator.tryClaim())
        verify(exactly = 1) { crashReporter.recordNonFatal(any(), "save_failed") }
    }

    /**
     * Teardown is simulated by having the segment query throw `CancellationException`, rather
     * than by cancelling the scope. A cancellation caught as an ordinary failure would both
     * break the cancellation chain and leave a failure message on a screen the user never saw
     * fail.
     */
    @Test
    fun `a cancelled preflight is not reported as a failure (issue 137)`() = runTest {
        coEvery { segmentManager.getSegmentsInRange(any(), any()) } throws
            CancellationException("scope cleared")

        val viewModel = buildViewModel()
        viewModel.requestSave()
        advanceUntilIdle()

        assertNull(viewModel.uiState.value.errorMessage)
        assertFalse(viewModel.uiState.value.launchSavePicker)
        verify(exactly = 0) { crashReporter.recordNonFatal(any(), any()) }
        assertNotNull("the slot is still given back", saveCoordinator.tryClaim())
    }

    /** A refusal that arrives after the picker ran must not leave its 0-byte file behind. */
    @Test
    fun `a save refused while one is in flight deletes the file its picker created`() = runTest {
        val firstUri = mockk<Uri>()
        val strayUri = mockk<Uri>()
        val firstSave = CompletableDeferred<SaveResult>()
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } coAnswers { firstSave.await() }

        val viewModel = buildViewModel()
        viewModel.saveRecording(firstUri)
        advanceUntilIdle()

        viewModel.saveRecording(strayUri)
        advanceUntilIdle()

        verify(exactly = 1) { DocumentsContract.deleteDocument(contentResolver, strayUri) }
        verify(exactly = 0) { DocumentsContract.deleteDocument(contentResolver, firstUri) }

        firstSave.complete(SaveResult.Success)
        advanceUntilIdle()
    }

    @Test
    fun `saveRecording error path deletes empty output uri (issue 23)`() = runTest {
        val uri = mockk<Uri>()
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } returns
            SaveResult.Error("no data")

        val viewModel = openScreen()
        viewModel.saveRecording(uri)
        advanceUntilIdle()

        verify(exactly = 1) { DocumentsContract.deleteDocument(contentResolver, uri) }
        assertEquals("no data", viewModel.uiState.value.errorMessage)
        assertFalse("a stuck flag leaves Save dead", viewModel.uiState.value.saveInProgress)
    }

    @Test
    fun `saveRecording upgrade-required path also deletes empty output uri`() = runTest {
        val uri = mockk<Uri>()
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } returns
            SaveResult.UpgradeRequired(BlockReason.SAVE_RANGE_EXCEEDS_FREE_LIMIT)

        val viewModel = openScreen()
        viewModel.saveRecording(uri)
        advanceUntilIdle()

        verify(exactly = 1) { DocumentsContract.deleteDocument(contentResolver, uri) }
        assertTrue(viewModel.uiState.value.showUpgradeDialog)
    }

    @Test
    fun `saveRecording success path does not delete output uri`() = runTest {
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } returns SaveResult.Success

        val viewModel = buildViewModel()
        viewModel.saveRecording(mockk())
        advanceUntilIdle()

        verify(exactly = 0) { DocumentsContract.deleteDocument(any(), any()) }
    }

    @Test
    fun `every successful save is reported with its duration (issue 130)`() = runTest {
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } returns SaveResult.Success

        repeat(2) {
            val claim = saveCoordinator.tryClaim()!!
            saveCoordinator.save(claim, startTime = 1_000L, endTime = 601_000L, outputUri = mockk())
            advanceUntilIdle()
        }

        verify(exactly = 2) { analytics.recordingSaved(600_000L) }
    }

    @Test
    fun `a failed or refused save is never reported as saved (issue 130)`() = runTest {
        coEvery { saveRecordingUseCase.execute(any(), any(), any()) } returnsMany listOf(
            SaveResult.Error("no data"),
            SaveResult.UpgradeRequired(BlockReason.SAVE_RANGE_EXCEEDS_FREE_LIMIT)
        )

        repeat(2) {
            val claim = saveCoordinator.tryClaim()!!
            saveCoordinator.save(claim, startTime = 0L, endTime = 60_000L, outputUri = mockk())
            advanceUntilIdle()
        }

        verify(exactly = 0) { analytics.recordingSaved(any()) }
    }

    @Test
    fun `starting a recording from the screen is reported (issue 130)`() = runTest {
        mockkObject(RecordingService.Companion)
        try {
            every { RecordingService.start(any()) } just Runs

            buildViewModel().toggleRecording()
            advanceUntilIdle()

            verify(exactly = 1) { RecordingService.start(context) }
            verify(exactly = 1) { analytics.recordingStarted() }
        } finally {
            unmockkObject(RecordingService.Companion)
        }
    }

    @Test
    fun `starting a recording raises the keep-alive tip (issue 161)`() = runTest {
        mockkObject(RecordingService.Companion)
        try {
            every { RecordingService.start(any()) } just Runs

            buildViewModel().toggleRecording()
            advanceUntilIdle()

            coVerify(exactly = 1) { appPreferences.raiseKeepAliveTipOnce() }
        } finally {
            unmockkObject(RecordingService.Companion)
        }
    }

    /**
     * `toggleRecording` is a bare `viewModelScope.launch` and its preference writes reach
     * DataStore: a throw used to go to the thread's uncaught-exception handler and kill the app,
     * and a throw from the flag write *before* `RecordingService.start` meant the tap never
     * started a recording at all (issue 192).
     */
    @Test
    fun `a failed recovery-flag write still starts the recording, reported not fatal (issue 192)`() =
        runTest {
            mockkObject(RecordingService.Companion)
            try {
                every { RecordingService.start(any()) } just Runs
                coEvery { appPreferences.setWasRecordingBeforeShutdown(any()) } throws IOException("boom")

                buildViewModel().toggleRecording()
                advanceUntilIdle()

                verify(exactly = 1) { RecordingService.start(context) }
                verify(exactly = 1) { analytics.recordingStarted() }
                coVerify(exactly = 1) { appPreferences.raiseKeepAliveTipOnce() }
                verify(exactly = 1) { crashReporter.recordNonFatal(any(), "preference_write_failed") }
            } finally {
                unmockkObject(RecordingService.Companion)
            }
        }

    @Test
    fun `a failed keep-alive tip write after starting is reported, not fatal (issue 192)`() =
        runTest {
            mockkObject(RecordingService.Companion)
            try {
                every { RecordingService.start(any()) } just Runs
                coEvery { appPreferences.raiseKeepAliveTipOnce() } throws IOException("boom")

                buildViewModel().toggleRecording()
                advanceUntilIdle()

                verify(exactly = 1) { RecordingService.start(context) }
                verify(exactly = 1) { crashReporter.recordNonFatal(any(), "preference_write_failed") }
            } finally {
                unmockkObject(RecordingService.Companion)
            }
        }

    @Test
    fun `a failed recovery-flag write still stops the recording, reported not fatal (issue 192)`() =
        runTest {
            mockkObject(RecordingService.Companion)
            try {
                every { RecordingService.isRunning } returns MutableStateFlow(true)
                every { RecordingService.stop(any()) } just Runs
                coEvery { appPreferences.setWasRecordingBeforeShutdown(any()) } throws IOException("boom")
                val viewModel = buildViewModel()
                advanceUntilIdle()
                assertTrue(viewModel.uiState.value.isRecording)

                viewModel.toggleRecording()
                advanceUntilIdle()

                verify(exactly = 1) { RecordingService.stop(context) }
                verify(exactly = 1) { crashReporter.recordNonFatal(any(), "preference_write_failed") }
            } finally {
                unmockkObject(RecordingService.Companion)
            }
        }

    @Test
    fun `a cancelled preference write is not reported as a failure (issue 192)`() = runTest {
        mockkObject(RecordingService.Companion)
        try {
            every { RecordingService.start(any()) } just Runs
            coEvery { appPreferences.setWasRecordingBeforeShutdown(any()) } throws
                CancellationException("scope cleared")

            buildViewModel().toggleRecording()
            advanceUntilIdle()

            verify(exactly = 0) { crashReporter.recordNonFatal(any(), any()) }
            verify(exactly = 0) { RecordingService.start(any()) }
            verify(exactly = 0) { analytics.recordingStarted() }
        } finally {
            unmockkObject(RecordingService.Companion)
        }
    }

    @Test
    fun `a failed keep-alive answer write is reported, not fatal (issue 192)`() = runTest {
        coEvery { appPreferences.setKeepAliveTipAnswered() } throws IOException("boom")

        buildViewModel().answerKeepAliveTip()
        advanceUntilIdle()

        verify(exactly = 1) { crashReporter.recordNonFatal(any(), "preference_write_failed") }
    }

    @Test
    fun `the keep-alive tip follows its stored state (issue 161)`() = runTest {
        val visible = MutableStateFlow(false)
        every { appPreferences.keepAliveTipVisible } returns visible
        val viewModel = buildViewModel()
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.showKeepAliveTip)

        visible.value = true
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.showKeepAliveTip)

        visible.value = false
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.showKeepAliveTip)
    }

    @Test
    fun `answering the keep-alive tip stores the answer (issue 161)`() = runTest {
        buildViewModel().answerKeepAliveTip()
        advanceUntilIdle()

        coVerify(exactly = 1) { appPreferences.setKeepAliveTipAnswered() }
    }
}
