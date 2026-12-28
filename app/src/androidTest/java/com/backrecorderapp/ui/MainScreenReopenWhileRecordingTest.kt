package com.backrecorderapp.ui

import android.Manifest
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.db.AppDatabase
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.waveform.WaveformRepository
import com.backrecorderapp.service.RecordingService
import com.backrecorderapp.service.recorder.FakeAudioRecorderFactory
import com.backrecorderapp.testing.BlockedFile
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.awaitRecordingService
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.clearRecordedState
import com.backrecorderapp.testing.createNotificationChannels
import com.backrecorderapp.testing.stopRecordingAndSettle
import com.backrecorderapp.ui.components.WAVEFORM_CANVAS_TEST_TAG
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import javax.inject.Inject

/**
 * What the main screen draws while it is still loading: the recording status on its first frame
 * (#196), and the time range, presets and Save before any waveform file has been read (#178).
 *
 * `MainViewModelWaveformTest` pins both on the view model's state; this pins them on the screen.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class MainScreenReopenWhileRecordingTest {

    @Inject lateinit var recorderFactory: FakeAudioRecorderFactory
    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var database: AppDatabase
    @Inject lateinit var segmentDao: SegmentDao
    @Inject lateinit var waveformRepository: WaveformRepository

    private val preferences = PreferenceSnapshot()

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS
    )

    @get:Rule(order = 2)
    val cleanUpAfterwards = cleanUpRule(hiltRule) {
        try {
            runBlocking { stopRecordingAndSettle(recorderFactory) }
        } finally {
            recorderFactory.reset()
            clearRecordedState(segmentDao)
            runBlocking { preferences.restoreAll() }
        }
    }

    @get:Rule(order = 3)
    val returningUserState = object : ExternalResource() {
        override fun before() {
            recorderFactory.reset()
            clearRecordedState(segmentDao)
            createNotificationChannels()
            runBlocking {
                preferences.capture(appPreferences.disclaimerAccepted, appPreferences::setDisclaimerAccepted)
                appPreferences.setDisclaimerAccepted(true)
                preferences.capture(appPreferences.privacyChoicesMade, appPreferences::setPrivacyChoicesMade)
                appPreferences.setPrivacyChoicesMade(true)
            }
        }
    }

    /** Launches nothing itself: both tests need state in place that only their body can set up. */
    @get:Rule(order = 4)
    val composeRule = createEmptyComposeRule()

    /**
     * The clock is stepped by hand, and the status read after every frame: waiting for "Recording"
     * would also pass on a screen that says "Not recording" until the segments have loaded. They
     * are held back meanwhile, since a quick database can answer before the first frame is laid out.
     */
    @Test
    fun reopenedWhileRecordingTheScreenNeverSaysNotRecording() {
        // The service can only take the microphone while the app is in the foreground.
        ActivityScenario.launch(MainActivity::class.java).use {
            RecordingService.start(appContext)
            runBlocking { awaitRecordingService(running = true) }
            recorderFactory.awaitRecorder(index = 0)
        }
        assertTrue("Closing the app stopped the recording", RecordingService.isRunning.value)

        composeRule.mainClock.autoAdvance = false
        val databaseAnswers = holdDatabase()
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                stepFramesUntil("the recording status") {
                    isShown(RECORDING) && isShown(string(R.string.stop_recording))
                }
                assertFalse(
                    "The segments were not held back, so the status proves nothing",
                    isShown(string(R.string.select_time_range))
                )
                databaseAnswers.countDown()
                stepFramesUntil("the segments") { isShown(string(R.string.select_time_range)) }
            }
        } finally {
            databaseAnswers.countDown()
        }
    }

    private fun stepFramesUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        do {
            assertTrue("The reopened screen never showed $what", System.currentTimeMillis() < deadline)
            composeRule.mainClock.advanceTimeByFrame()
            assertFalse(
                "The reopened screen says it is not recording, before showing $what",
                isShown(FirstLaunchScreens.NOT_RECORDING) || isShown(string(R.string.start_recording))
            )
        } while (!condition())
    }

    /** Fills Room's threads, so every query from now on waits for the returned latch. */
    private fun holdDatabase(): CountDownLatch {
        val release = CountDownLatch(1)
        repeat(DATABASE_BLOCKERS) { database.queryExecutor.execute { release.await() } }
        return release
    }

    @Test
    fun theControlsAreOnScreenBeforeTheWaveformFilesAreRead() {
        val waveform = BlockedFile(File(appContext.cacheDir, "waveforms/blocked.bin"))
        seedCompletedSegment(waveform.file)
        val amplitudes = File(appContext.cacheDir, "waveforms/amplitudes.bin")
        waveformRepository.saveAmplitudes(amplitudes, List(WAVEFORM_SAMPLES) { 1f })

        waveform.use {
            waveform.releaseAfter(HOLD_LIMIT_MS, amplitudes.readBytes())
            ActivityScenario.launch(MainActivity::class.java).use {
                composeRule.waitUntil("the waveform file to be opened", TIMEOUT_MS) {
                    waveform.isBeingRead()
                }

                composeRule.waitUntil("the time range to appear", TIMEOUT_MS) {
                    isShown(string(R.string.select_time_range))
                }
                composeRule.onNodeWithText(string(R.string.select_time_range)).assertIsDisplayed()
                PRESETS.forEach { composeRule.onNodeWithText(string(it)).assertIsDisplayed() }
                composeRule.onNodeWithContentDescription(SAVE_FAB).assertIsDisplayed()
                composeRule.onNodeWithTag(WAVEFORM_CANVAS_TEST_TAG).performScrollTo()
                val barsWhileBlocked = drawnBars()
                assertFalse(
                    "The controls only appeared once the waveform file had been read",
                    waveform.isReleased
                )
                assertEquals("Bars were drawn from a file nobody has read", 0, barsWhileBlocked)

                waveform.release(amplitudes.readBytes())
                composeRule.waitUntil("the waveform bars to be drawn", TIMEOUT_MS) {
                    drawnBars() >= MIN_BARS
                }
            }
        }
    }

    private fun seedCompletedSegment(waveformFile: File) = runBlocking {
        val end = System.currentTimeMillis() - 1_000L
        segmentDao.insert(
            SegmentEntity(
                id = "seeded",
                filePath = File(appContext.cacheDir, "segments/seeded.m4a").absolutePath,
                waveformPath = waveformFile.absolutePath,
                startTime = end - SEGMENT_MS,
                endTime = end,
                durationMs = SEGMENT_MS,
                isComplete = true
            )
        )
    }

    /**
     * Bars crossed by a line through the upper half of the waveform, where silence draws nothing
     * and the row is one flat colour. The outer tenths are left out: the handle lines are there.
     */
    private fun drawnBars(): Int {
        val pixels = composeRule.onNodeWithTag(WAVEFORM_CANVAS_TEST_TAG).captureToImage().toPixelMap()
        val y = pixels.height / 2 - with(composeRule.density) { BAR_PROBE_OFFSET.roundToPx() }
        val row = (pixels.width / 10 until pixels.width * 9 / 10).map { pixels[it, y].luminance() }
        val middle = (row.min() + row.max()) / 2
        return row.zipWithNext().count { (left, right) -> left > middle && right <= middle }
    }

    private fun isShown(text: String): Boolean =
        composeRule.onAllNodesWithText(text).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun string(id: Int): String = appContext.getString(id)

    private companion object {
        const val RECORDING = "Recording"
        const val SAVE_FAB = "Save Recording"
        val PRESETS = listOf(
            R.string.preset_5_min, R.string.preset_15_min, R.string.preset_1_hour, R.string.preset_all
        )
        const val TIMEOUT_MS = 30_000L

        /** Well over the four threads of the executor Room uses by default. */
        const val DATABASE_BLOCKERS = 16

        /** Longer than a slow launch and both waits together, so only a hung screen reaches it. */
        const val HOLD_LIMIT_MS = 90_000L
        const val SEGMENT_MS = 20_000L
        const val WAVEFORM_SAMPLES = 100
        const val MIN_BARS = 40
        val BAR_PROBE_OFFSET = 30.dp
    }
}
