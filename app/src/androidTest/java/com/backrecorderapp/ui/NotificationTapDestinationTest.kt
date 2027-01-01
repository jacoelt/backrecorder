package com.backrecorderapp.ui

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.net.Uri
import android.os.SystemClock
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.UiDevice
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.segment.SegmentManager
import com.backrecorderapp.domain.SaveCoordinator
import com.backrecorderapp.notification.EXTRA_SHOW_MAIN_SCREEN
import com.backrecorderapp.notification.mainActivityIntent
import com.backrecorderapp.notification.notifyRecordingInterruptedByReboot
import com.backrecorderapp.retention.ExpiryWarningNotifier
import com.backrecorderapp.service.RecordingService
import com.backrecorderapp.service.recorder.FakeAudioRecorderFactory
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.awaitRecordingService
import com.backrecorderapp.testing.awaitUntil
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.clearRecordedState
import com.backrecorderapp.testing.createNotificationChannels
import com.backrecorderapp.testing.stopRecordingAndSettle
import com.backrecorderapp.util.TimeUtils
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import javax.inject.Inject

/**
 * A notification tap shows the main screen, whichever screen the user left open (#190).
 *
 * That a tap cannot skip the first-launch steps is [FirstLaunchFlowTest]'s and [PrivacyStepTest]'s.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class NotificationTapDestinationTest {

    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var recorderFactory: FakeAudioRecorderFactory
    @Inject lateinit var saveCoordinator: SaveCoordinator
    @Inject lateinit var segmentDao: SegmentDao

    @Inject lateinit var expiryWarningNotifier: ExpiryWarningNotifier

    private val preferences = PreferenceSnapshot()

    private val device: UiDevice
        get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    private val notificationManager = appContext.getSystemService(NotificationManager::class.java)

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
            notificationManager.cancelAll()
            runBlocking { preferences.restoreAll() }
        }
    }

    @get:Rule(order = 3)
    val returningUser = object : ExternalResource() {
        override fun before() {
            recorderFactory.reset()
            clearRecordedState(segmentDao)
            createNotificationChannels()
            runBlocking {
                preferences.capture(
                    appPreferences.disclaimerAccepted,
                    appPreferences::setDisclaimerAccepted
                )
                appPreferences.setDisclaimerAccepted(true)
                preferences.capture(
                    appPreferences.privacyChoicesMade,
                    appPreferences::setPrivacyChoicesMade
                )
                appPreferences.setPrivacyChoicesMade(true)
            }
        }
    }

    @get:Rule(order = 4)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun theRecordingNoticeShowsTheRecordingFromSettings() {
        FirstLaunchScreens.awaitMainScreen(composeRule)
        FirstLaunchScreens.startRecording(composeRule)
        runBlocking { awaitRecordingService(running = true) }
        openSettings()

        NotificationTaps.tapAndAwaitDelivery(
            composeRule,
            NotificationTaps.awaitPosted(string(R.string.notification_recording_title)).contentIntent
        )

        awaitText(string(R.string.stop_recording))
        awaitGone(string(R.string.settings_cloud_storage))
    }

    @Test
    fun aTapClosesTheKeepAliveGuideAndTheSettingsUnderIt() {
        openSettings()
        openFromSettings(R.string.settings_keep_alive_desc, shows = R.string.keep_alive_battery_heading)

        NotificationTaps.tapAndAwaitDelivery(composeRule)

        FirstLaunchScreens.awaitMainScreen(composeRule)
        awaitGone(string(R.string.keep_alive_battery_heading))
        awaitGone(string(R.string.settings_cloud_storage))
    }

    @Test
    fun aTapClosesTheDisclaimerReview() {
        openSettings()
        openFromSettings(R.string.settings_view_disclaimer, shows = R.string.disclaimer_title)

        NotificationTaps.tapAndAwaitDelivery(composeRule)

        FirstLaunchScreens.awaitMainScreen(composeRule)
        awaitGone(string(R.string.disclaimer_title))
        awaitGone(string(R.string.settings_cloud_storage))
    }

    @Test
    fun everyTapIsHonouredNotOnlyTheFirst() {
        repeat(2) {
            openSettings()

            NotificationTaps.tapAndAwaitDelivery(composeRule)

            FirstLaunchScreens.awaitMainScreen(composeRule)
            awaitGone(string(R.string.settings_cloud_storage))
        }
    }

    /** Coming back from the launcher is not a tap: the user keeps the screen they left. */
    @Test
    fun anIntentThatIsNotATapLeavesSettingsOpen() {
        openSettings()
        val plain = PendingIntent.getActivity(
            appContext,
            PLAIN_REQUEST_CODE,
            mainActivityIntent(appContext).apply { removeExtra(EXTRA_SHOW_MAIN_SCREEN) },
            PendingIntent.FLAG_IMMUTABLE
        )

        NotificationTaps.tapAndAwaitDelivery(composeRule, plain)

        composeRule.onNodeWithText(string(R.string.settings_cloud_storage)).assertExists()
    }

    /** The message is only ever shown on the main screen, so in Settings it has to wait for it. */
    @Test
    fun tappingASaveFailureInSettingsShowsItsMessage() {
        openSettings()
        failASave()
        val notice = NotificationTaps.awaitPosted(string(R.string.save_failed_title))
        composeRule.onNodeWithText(NOTHING_RECORDED).assertDoesNotExist()

        NotificationTaps.tapAndAwaitDelivery(composeRule, notice.contentIntent)

        awaitText(NOTHING_RECORDED)
        FirstLaunchScreens.awaitMainScreen(composeRule)
    }

    /** "Resume recording" (#244) is carried out by the main screen, so it has to get there too. */
    @Test
    fun resumingAfterARebootFromSettingsStartsRecordingOnTheMainScreen() {
        openSettings()
        notifyRecordingInterruptedByReboot(appContext)
        val notice = NotificationTaps.awaitPosted(string(R.string.recording_interrupted_title))

        NotificationTaps.tapAndAwaitDelivery(composeRule, notice.actions.single().actionIntent)

        awaitText(string(R.string.stop_recording))
        assertTrue("The recording was not resumed", RecordingService.isRunning.value)
        recorderFactory.awaitRecorder(index = 0)
    }

    /** Only its button may start the microphone; the notice itself just opens the app. */
    @Test
    fun tappingTheRestartNoticeItselfDoesNotStartRecording() {
        openSettings()
        notifyRecordingInterruptedByReboot(appContext)
        val notice = NotificationTaps.awaitPosted(string(R.string.recording_interrupted_title))

        NotificationTaps.tapAndAwaitDelivery(composeRule, notice.contentIntent)

        FirstLaunchScreens.awaitMainScreen(composeRule)
        awaitGone(string(R.string.settings_cloud_storage))
        assertNeverWithin(WATCH_MS, "Tapping the notice started a recording") {
            RecordingService.isRunning.value || recorderFactory.startedCount() > 0
        }
    }

    /** A main screen opened over Settings looks right until Back reveals what is under it. */
    @Test
    fun backAfterATapLeavesTheAppInsteadOfReturningToSettings() {
        openSettings()
        NotificationTaps.tapAndAwaitDelivery(composeRule)
        FirstLaunchScreens.awaitMainScreen(composeRule)
        awaitGone(string(R.string.settings_cloud_storage))

        device.pressBack()

        runBlocking {
            awaitUntil("Back did not leave the app") {
                !composeRule.activityRule.scenario.state.isAtLeast(Lifecycle.State.STARTED)
            }
        }
    }

    @Test
    fun theRecordingFailedNoticeShowsTheStoppedRecordingFromSettings() {
        FirstLaunchScreens.awaitMainScreen(composeRule)
        FirstLaunchScreens.startRecording(composeRule)
        recorderFactory.awaitRecorder(index = 0).feed(FED_MS)
        openSettings()
        recorderFactory.failNextStart()
        runBlocking { runCatching { RecordingService.flushCurrentSegment() } }
        val notice = NotificationTaps.awaitPosted(string(R.string.notification_recording_failed_title))

        NotificationTaps.tapAndAwaitDelivery(composeRule, notice.contentIntent)

        FirstLaunchScreens.awaitMainScreen(composeRule)
        awaitGone(string(R.string.settings_cloud_storage))
    }

    @Test
    fun theDeletionWarningSelectsTheExpiringAudioFromSettings() {
        val end = System.currentTimeMillis() - SegmentManager.MAX_SEGMENT_AGE_MS + EXPIRES_IN_MS
        seedSession(end, EXPIRING_MS)
        awaitText(selected(DEFAULT_SELECTION_MS))
        openSettings()
        expiryWarningNotifier.notifyAudioExpiring(
            stoppedAt = end,
            deletionAt = end + SegmentManager.MAX_SEGMENT_AGE_MS
        )
        val notice = NotificationTaps.awaitPosted(string(R.string.expiry_warning_title))

        NotificationTaps.tapAndAwaitDelivery(composeRule, notice.contentIntent)

        FirstLaunchScreens.awaitMainScreen(composeRule)
        awaitText(selected(EXPIRING_MS))
        awaitGone(string(R.string.settings_cloud_storage))
    }

    /** Chosen before recording starts, so the live edge does not move the selection meanwhile. */
    @Test
    fun tappingOnTheMainScreenKeepsTheSelectionAndTheRecorder() {
        seedSession(System.currentTimeMillis(), RECENT_MS)
        awaitText(selected(DEFAULT_SELECTION_MS))
        composeRule.onNodeWithText(string(R.string.preset_15_min)).performScrollTo().performClick()
        awaitText(selected(CHOSEN_SELECTION_MS))
        FirstLaunchScreens.startRecording(composeRule)
        recorderFactory.awaitRecorder(index = 0)
        val recordingNotice =
            NotificationTaps.awaitPosted(string(R.string.notification_recording_title)).contentIntent

        repeat(2) { NotificationTaps.tapAndAwaitDelivery(composeRule, recordingNotice) }

        // A rotation closes one recorder before it opens the next, so two open at once is never one.
        assertNeverWithin(WATCH_MS, "A tap changed the selection or opened a second recorder") {
            val started = recorderFactory.startedCount()
            started - recorderFactory.finalizedCount() > 1 || !isShown(selected(CHOSEN_SELECTION_MS))
        }
        assertTrue("A tap stopped the recording", RecordingService.isRunning.value)
    }

    @Test
    fun aTapClosesTheSavePickerAndSaveStillWorks() {
        seedSession(System.currentTimeMillis(), RECENT_MS)
        awaitText(selected(DEFAULT_SELECTION_MS))
        openSavePicker()

        NotificationTaps.tapAndAwaitDelivery(composeRule)

        assertTrue("The tap left the picker open", SavePicker.awaitClosed(device))
        awaitResumed()
        FirstLaunchScreens.awaitMainScreen(composeRule)
        openSavePicker()
    }

    @Test
    fun aRealTapInTheShadeShowsTheMainScreen() {
        openSettings()
        notifyRecordingInterruptedByReboot(appContext)
        NotificationTaps.awaitPosted(string(R.string.recording_interrupted_title))

        device.openNotification()
        SystemNotifications.tap(device, composeRule, string(R.string.recording_interrupted_title))

        FirstLaunchScreens.awaitMainScreen(composeRule)
        awaitGone(string(R.string.settings_cloud_storage))
    }

    @Test
    fun aRealTapOnTheLockScreenShowsTheMainScreenOnceUnlocked() {
        openSettings()
        notifyRecordingInterruptedByReboot(appContext)
        NotificationTaps.awaitPosted(string(R.string.recording_interrupted_title))

        SystemNotifications.whileLocked(device) {
            SystemNotifications.tap(device, composeRule, string(R.string.recording_interrupted_title))
            SystemNotifications.awaitUnlocked()
        }

        awaitResumed()
        FirstLaunchScreens.awaitMainScreen(composeRule)
        awaitGone(string(R.string.settings_cloud_storage))
    }

    private fun openSavePicker() {
        composeRule.onNodeWithContentDescription("Save Recording").performClick()
        assertTrue("Save did not open the file picker", SavePicker.awaitOpen(device))
    }

    private fun awaitResumed() = runBlocking {
        awaitUntil("The app never came back to the front") {
            composeRule.activityRule.scenario.state == Lifecycle.State.RESUMED
        }
    }

    /** The row has no file behind it: an unreadable waveform draws as silence. */
    private fun seedSession(end: Long, durationMs: Long) = runBlocking {
        segmentDao.insert(
            SegmentEntity(
                id = "seeded",
                filePath = "seeded.m4a",
                waveformPath = "seeded.bin",
                startTime = end - durationMs,
                endTime = end,
                durationMs = durationMs,
                isComplete = true
            )
        )
    }

    private fun selected(durationMs: Long): String =
        appContext.getString(R.string.waveform_selection_length, TimeUtils.durationString(durationMs))

    private fun assertNeverWithin(windowMs: Long, message: String, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + windowMs
        composeRule.waitUntil(windowMs + FirstLaunchScreens.AWAIT_TIMEOUT_MS) {
            assertFalse(message, condition())
            SystemClock.elapsedRealtime() >= until
        }
    }

    /** Nothing has been recorded, so a save of any range fails. */
    private fun failASave() {
        val claim = checkNotNull(saveCoordinator.tryClaim())
        val now = System.currentTimeMillis()
        assertTrue(
            saveCoordinator.save(claim, now - 60_000L, now, Uri.parse("content://no.such.provider/1"))
        )
    }

    private fun openSettings() {
        awaitText(string(R.string.disclaimer_reminder))
        composeRule.onNodeWithContentDescription("Settings").performClick()
        awaitText(string(R.string.settings_cloud_storage))
        awaitGone(string(R.string.disclaimer_reminder))
    }

    private fun openFromSettings(row: Int, shows: Int) {
        composeRule.onNodeWithText(string(row)).performScrollTo().performClick()
        awaitText(string(shows))
        awaitGone(string(row))
    }

    private fun awaitText(text: String) =
        composeRule.waitUntil("\"$text\" to be shown", FirstLaunchScreens.AWAIT_TIMEOUT_MS) {
            isShown(text)
        }

    private fun awaitGone(text: String) =
        composeRule.waitUntil("\"$text\" to be gone", FirstLaunchScreens.AWAIT_TIMEOUT_MS) {
            !isShown(text)
        }

    private fun isShown(text: String): Boolean =
        composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun string(id: Int): String = appContext.getString(id)

    private companion object {
        const val NOTHING_RECORDED = "No recorded data found for the selected time range"

        /** Extras do not tell intents apart, so this must be no notification's own code. */
        const val PLAIN_REQUEST_CODE = 190

        const val MINUTE_MS = 60_000L
        const val DEFAULT_SELECTION_MS = 5 * MINUTE_MS
        const val CHOSEN_SELECTION_MS = 15 * MINUTE_MS
        const val RECENT_MS = 20 * MINUTE_MS
        const val EXPIRING_MS = 10 * MINUTE_MS
        const val EXPIRES_IN_MS = 6 * 60 * MINUTE_MS
        const val FED_MS = 1_000L

        /** A wrong start shows up well within a second of the tap. */
        const val WATCH_MS = 3_000L
    }
}
