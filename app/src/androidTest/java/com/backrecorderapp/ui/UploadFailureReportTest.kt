package com.backrecorderapp.ui

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.NotificationCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.UiDevice
import com.backrecorderapp.BackRecorderApp
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.billing.FakeBillingRepository
import com.backrecorderapp.data.billing.SubscriptionStatus
import com.backrecorderapp.data.cloud.DriveAuthManager
import com.backrecorderapp.data.cloud.FakeDriveAuthorizationClient
import com.backrecorderapp.data.cloud.FakeDriveServer
import com.backrecorderapp.data.cloud.SavedRecordingUploader
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.CloudUploadMode
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.STATE_TIMEOUT_MS
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.awaitUntil
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.createNotificationChannels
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
import javax.inject.Inject

/**
 * What the user is told when a saved recording's Drive copy fails (#84, #199, #212): the message on the
 * main screen, and the notification, whose lock-screen version must not name the recording. And that
 * they are told nothing when the copy gets there in the end.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class UploadFailureReportTest {

    @Inject lateinit var server: FakeDriveServer
    @Inject lateinit var authorizationClient: FakeDriveAuthorizationClient
    @Inject lateinit var billing: FakeBillingRepository
    @Inject lateinit var driveAuthManager: DriveAuthManager
    @Inject lateinit var savedRecordingUploader: SavedRecordingUploader
    @Inject lateinit var appPreferences: AppPreferences

    private val preferences = PreferenceSnapshot()

    private val notificationManager = appContext.getSystemService(NotificationManager::class.java)

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val permissionRule: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)

    @get:Rule(order = 2)
    val cleanUpAfterwards = cleanUpRule(hiltRule) {
        server.stop()
        server.reset()
        authorizationClient.reset()
        billing.setUnresolved()
        notificationManager.cancelAll()
        stagedUploads().forEach { it.delete() }
        setWifiEnabled(true)
        runBlocking {
            preferences.restoreAll()
            driveAuthManager.signOut()
        }
    }

    @get:Rule(order = 3)
    val seed = object : ExternalResource() {
        override fun before() {
            server.reset()
            server.start()
            authorizationClient.reset()
            authorizationClient.grantAccess()
            billing.setStatus(SubscriptionStatus.ACTIVE)
            createNotificationChannels()
            notificationManager.cancelAll()
            runBlocking {
                preferences.capture(
                    appPreferences.disclaimerAccepted,
                    appPreferences::setDisclaimerAccepted
                )
                preferences.capture(
                    appPreferences.privacyChoicesMade,
                    appPreferences::setPrivacyChoicesMade
                )
                preferences.capture(
                    appPreferences.cloudUploadMode,
                    appPreferences::setCloudUploadMode
                )
                appPreferences.setDisclaimerAccepted(true)
                appPreferences.setPrivacyChoicesMade(true)
                appPreferences.setCloudUploadMode(CloudUploadMode.ALWAYS_ON)
                assertEquals(
                    DriveAuthManager.AuthorizationOutcome.Authorized,
                    driveAuthManager.authorize()
                )
            }
        }
    }

    @get:Rule(order = 4)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun aFailedDriveCopyIsReportedOnScreenAndInOneDiscreetNotification() {
        FirstLaunchScreens.awaitMainScreen(composeRule)
        val message = appContext.getString(R.string.cloud_saved_upload_failed, RECORDING_NAME)
        assertTrue("The message must name the recording", RECORDING_NAME in message)

        server.refuseUploadsForFullStorage()
        enqueueSavedRecording()

        composeRule.waitUntil(STATE_TIMEOUT_MS) {
            composeRule.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(message).assertIsDisplayed()

        val title = appContext.getString(R.string.cloud_saved_upload_failed_title)
        awaitUploadFinished()
        val posted = cloudNotifications()
        assertEquals("Upload-failure notifications", 1, posted.size)
        val notification = posted.single()
        // Being offline is reported with the same words, without Drive ever being asked.
        assertEquals(
            "Uploads refused for a full Drive",
            1,
            server.recordedCalls().count { it.status == 403 }
        )
        assertEquals(title, notification.text(Notification.EXTRA_TITLE))
        assertEquals(message, notification.text(Notification.EXTRA_TEXT))
        assertEquals(message, notification.text(Notification.EXTRA_BIG_TEXT))

        // Android shows the public version on a lock screen only for a private notification.
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, notification.visibility)
        val publicVersion = notification.publicVersion
        assertEquals(title, publicVersion.text(Notification.EXTRA_TITLE))
        assertEquals(
            appContext.getString(R.string.cloud_saved_upload_failed_generic),
            publicVersion.text(Notification.EXTRA_TEXT)
        )
        publicVersion.extras.keySet().forEach { key ->
            @Suppress("DEPRECATION")
            val value = publicVersion.extras.get(key).toString()
            assertFalse("The public version names the recording in $key", RECORDING_NAME in value)
        }
    }

    /** The message is only ever shown on the main screen, so the tap has to lead there (#190). */
    @Test
    fun tappingTheNotificationInSettingsShowsTheMessage() {
        FirstLaunchScreens.awaitMainScreen(composeRule)
        val message = appContext.getString(R.string.cloud_saved_upload_failed, RECORDING_NAME)
        composeRule.onNodeWithContentDescription("Settings").performClick()
        composeRule.waitUntil(STATE_TIMEOUT_MS) {
            composeRule.onAllNodesWithText(appContext.getString(R.string.start_recording))
                .fetchSemanticsNodes().isEmpty()
        }

        server.refuseUploadsForFullStorage()
        enqueueSavedRecording()
        val notification = NotificationTaps.awaitPosted(
            appContext.getString(R.string.cloud_saved_upload_failed_title)
        )
        composeRule.onAllNodesWithText(message).assertCountEquals(0)

        NotificationTaps.tapAndAwaitDelivery(composeRule, notification.contentIntent)

        composeRule.waitUntil(STATE_TIMEOUT_MS) {
            composeRule.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(message).assertIsDisplayed()
        awaitUploadFinished()
    }

    /** The first check goes unanswered, so the uploader gives up on it and tries again (#199). */
    @Test
    fun aDriveThatAnswersAfterASilenceGetsOneCopyAndTheUserIsToldNothing() {
        FirstLaunchScreens.awaitMainScreen(composeRule)
        val message = appContext.getString(R.string.cloud_saved_upload_failed, RECORDING_NAME)

        server.ignoreNextReachabilityCheck()
        enqueueSavedRecording()

        // Looked for throughout: a message shown early would have left the screen by the end.
        awaitUploadFinished {
            composeRule.onAllNodesWithText(message).assertCountEquals(0)
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText(message).assertCountEquals(0)
        assertEquals("Upload-failure notifications", 0, cloudNotifications().size)

        assertEquals(
            "The first check must go unanswered and the second be answered",
            listOf(FakeDriveServer.UNANSWERED, 200),
            server.recordedCalls()
                .filter { it.path.trimEnd('/').endsWith("/about") && it.query["fields"] == "kind" }
                .map { it.status }
        )
        assertEquals("Copies on Drive", 1, server.entries().count { it.name == RECORDING_NAME })
    }

    /**
     * The network goes after the first attempt fails and comes back later (#212). On mobile data,
     * switching the setting to Wi-Fi only and back is that loss, without waiting on a radio.
     */
    @Test
    fun aCopyInterruptedByALostNetworkIsSentOnceItReturnsAndTheUserIsToldNothing() {
        FirstLaunchScreens.awaitMainScreen(composeRule)
        val message = appContext.getString(R.string.cloud_saved_upload_failed, RECORDING_NAME)
        setWifiEnabled(false)
        runBlocking {
            awaitUntil("The emulator never moved to mobile data") { isOnMobileData() }
        }

        server.failNextUploadBeforeStoring(beforeAnswering = {
            runBlocking { appPreferences.setCloudUploadMode(CloudUploadMode.WIFI_ONLY) }
        })
        enqueueSavedRecording()
        composeRule.waitUntil(STATE_TIMEOUT_MS) {
            server.recordedCalls().any { it.status == 500 }
        }

        val callsWhenLost = server.recordedCalls().size
        val backAt = SystemClock.elapsedRealtime() + NETWORK_LOSS_MS
        composeRule.waitUntil(STATE_TIMEOUT_MS) {
            composeRule.onAllNodesWithText(message).assertCountEquals(0)
            assertEquals("Requests sent without a network", callsWhenLost, server.recordedCalls().size)
            SystemClock.elapsedRealtime() >= backAt
        }
        runBlocking { appPreferences.setCloudUploadMode(CloudUploadMode.ALWAYS_ON) }

        awaitUploadFinished {
            composeRule.onAllNodesWithText(message).assertCountEquals(0)
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText(message).assertCountEquals(0)
        assertEquals("Upload-failure notifications", 0, cloudNotifications().size)
        assertEquals("Failed attempts", 1, server.recordedCalls().count { it.status == 500 })
        assertEquals("Copies on Drive", 1, server.entries().count { it.name == RECORDING_NAME })
    }

    private fun setWifiEnabled(enabled: Boolean) {
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            .executeShellCommand("svc wifi " + if (enabled) "enable" else "disable")
    }

    private fun isOnMobileData(): Boolean {
        val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
        val active = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
        return active.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            active.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun enqueueSavedRecording() {
        val saved = File(appContext.cacheDir, "upload-report.m4a").apply { writeBytes(ByteArray(64)) }
        savedRecordingUploader.enqueue(saved, RECORDING_NAME)
    }

    /** The uploader deletes its staged file last, after anything it reports. */
    private fun awaitUploadFinished(meanwhile: () -> Unit = {}) {
        composeRule.waitUntil(UPLOAD_TIMEOUT_MS) {
            meanwhile()
            stagedUploads().isEmpty()
        }
    }

    /**
     * Call once the upload is over. Notifications are posted in the order they were sent, so a
     * later one on another channel being up means any the upload sent are up too.
     */
    private fun cloudNotifications(): List<Notification> = runBlocking {
        notificationManager.notify(
            MARKER_ID,
            NotificationCompat.Builder(appContext, BackRecorderApp.RECOVERY_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .build()
        )
        awaitUntil("The marker notification was never posted") {
            notificationManager.activeNotifications.any { it.id == MARKER_ID }
        }
        notificationManager.activeNotifications.filter(::isOnCloudChannel).map { it.notification }
    }

    private fun isOnCloudChannel(posted: StatusBarNotification): Boolean =
        posted.notification.channelId == BackRecorderApp.CLOUD_CHANNEL_ID

    private fun Notification.text(key: String): String? = extras.getCharSequence(key)?.toString()

    private fun stagedUploads(): List<File> =
        File(appContext.cacheDir, "saved_uploads").listFiles().orEmpty().toList()

    private companion object {
        const val RECORDING_NAME = "Chat with HR.m4a"
        const val MARKER_ID = 1

        /** Outlasts the 2 s before the second attempt, and stays well inside the 60 s wait. */
        const val NETWORK_LOSS_MS = 5_000L

        /** Well over one unanswered check, which is given up on after 30 s at most, plus the retry. */
        const val UPLOAD_TIMEOUT_MS = 90_000L
    }
}
