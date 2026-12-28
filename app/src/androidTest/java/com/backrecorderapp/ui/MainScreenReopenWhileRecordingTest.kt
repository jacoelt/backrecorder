package com.backrecorderapp.ui

import android.Manifest
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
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
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.waveform.WaveformRepository
import com.backrecorderapp.service.RecordingService
import com.backrecorderapp.service.recorder.FakeAudioRecorderFactory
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
import java.io.FileDescriptor
import javax.inject.Inject
import kotlin.concurrent.thread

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
     * would also pass on a screen that says "Not recording" until the segments have loaded.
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
        ActivityScenario.launch(MainActivity::class.java).use {
            var framesBeforeSegments = 0
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            do {
                assertTrue(
                    "The segments never reached the screen ($framesBeforeSegments frames had a status)",
                    System.currentTimeMillis() < deadline
                )
                composeRule.mainClock.advanceTimeByFrame()
                assertFalse(
                    "The reopened screen says it is not recording, after $framesBeforeSegments correct frames",
                    isShown(FirstLaunchScreens.NOT_RECORDING) || isShown(string(R.string.start_recording))
                )
                val segmentsShown = isShown(string(R.string.select_time_range))
                val statusShown = isShown(RECORDING) && isShown(string(R.string.stop_recording))
                if (statusShown && !segmentsShown) framesBeforeSegments++
            } while (!segmentsShown)
            assertTrue(
                "The status was only ever drawn together with the segments",
                framesBeforeSegments > 0
            )
        }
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

        /** Longer than a slow launch and both waits together, so only a hung screen reaches it. */
        const val HOLD_LIMIT_MS = 90_000L
        const val SEGMENT_MS = 20_000L
        const val WAVEFORM_SAMPLES = 100
        const val MIN_BARS = 40
        val BAR_PROBE_OFFSET = 30.dp
    }

    /**
     * A named pipe in place of [file]: whoever reads it waits until [release] provides the content.
     */
    private class BlockedFile(val file: File) : AutoCloseable {
        private var writeEnd: FileDescriptor? = null

        var isReleased = false
            @Synchronized get
            private set

        init {
            file.parentFile?.mkdirs()
            Os.mkfifo(file.absolutePath, OsConstants.S_IRUSR or OsConstants.S_IWUSR)
        }

        /** Opening the write end without blocking succeeds only once a reader has the pipe open. */
        @Synchronized
        fun isBeingRead(): Boolean {
            if (writeEnd != null || isReleased) return true
            writeEnd = try {
                Os.open(file.absolutePath, OsConstants.O_WRONLY or OsConstants.O_NONBLOCK, 0)
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.ENXIO) throw e
                return false
            }
            return true
        }

        @Synchronized
        fun release(content: ByteArray) {
            if (isReleased) return
            isReleased = true
            // Read-write never blocks, so a pipe nobody has opened can be released too.
            val end = writeEnd ?: Os.open(file.absolutePath, OsConstants.O_RDWR, 0)
            // An ordinary file from here on, or the next reader would wait on a pipe nobody feeds.
            val readable = File(file.path + ".released").apply { writeBytes(content) }
            check(readable.renameTo(file)) { "Could not replace the pipe" }
            Os.write(end, content, 0, content.size)
            Os.close(end)
            writeEnd = null
        }

        /**
         * A screen that reads the file on the main thread would otherwise hang the whole test run
         * instead of failing this test.
         */
        fun releaseAfter(delayMs: Long, content: ByteArray) {
            thread(isDaemon = true) {
                Thread.sleep(delayMs)
                release(content)
            }
        }

        override fun close() = release(ByteArray(0))
    }
}
