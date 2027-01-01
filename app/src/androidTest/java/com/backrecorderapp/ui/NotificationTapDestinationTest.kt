package com.backrecorderapp.ui

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.net.Uri
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.domain.SaveCoordinator
import com.backrecorderapp.notification.EXTRA_SHOW_MAIN_SCREEN
import com.backrecorderapp.notification.mainActivityIntent
import com.backrecorderapp.notification.notifyRecordingInterruptedByReboot
import com.backrecorderapp.service.RecordingService
import com.backrecorderapp.service.recorder.FakeAudioRecorderFactory
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.awaitRecordingService
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.clearRecordedState
import com.backrecorderapp.testing.createNotificationChannels
import com.backrecorderapp.testing.stopRecordingAndSettle
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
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

    private val preferences = PreferenceSnapshot()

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
    }
}
