package com.backrecorderapp.ui

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.service.notification.StatusBarNotification
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.core.app.NotificationCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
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
 * What the user is told when a saved recording's Drive copy fails (#84, #199): the message on the
 * main screen, and the notification, whose lock-screen version must not name the recording.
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
        awaitMainScreen()
        val message = appContext.getString(R.string.cloud_saved_upload_failed, RECORDING_NAME)
        assertTrue("The message must name the recording", RECORDING_NAME in message)

        server.refuseUploadsForFullStorage()
        val saved = File(appContext.cacheDir, "upload-failure.m4a").apply { writeBytes(ByteArray(64)) }
        savedRecordingUploader.enqueue(saved, RECORDING_NAME)

        composeRule.waitUntil(STATE_TIMEOUT_MS) {
            composeRule.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(message).assertIsDisplayed()

        val title = appContext.getString(R.string.cloud_saved_upload_failed_title)
        val notification = theOnlyCloudNotification()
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

    private fun awaitMainScreen() {
        composeRule.waitUntil(STATE_TIMEOUT_MS) {
            composeRule.onAllNodesWithContentDescription("Settings")
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    /**
     * Counted only once the upload is over and the system has caught up with everything it posted.
     * Notifications are posted in the order they were sent, so a later one on another channel
     * being up means any duplicate would be too.
     */
    private fun theOnlyCloudNotification(): Notification = runBlocking {
        awaitUntil("The failed upload never finished") { stagedUploads().isEmpty() }

        notificationManager.notify(
            MARKER_ID,
            NotificationCompat.Builder(appContext, BackRecorderApp.RECOVERY_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .build()
        )
        awaitUntil("The marker notification was never posted") {
            notificationManager.activeNotifications.any { it.id == MARKER_ID }
        }

        val posted = notificationManager.activeNotifications.filter(::isOnCloudChannel)
        assertEquals("Upload-failure notifications", 1, posted.size)
        posted.single().notification
    }

    private fun isOnCloudChannel(posted: StatusBarNotification): Boolean =
        posted.notification.channelId == BackRecorderApp.CLOUD_CHANNEL_ID

    private fun Notification.text(key: String): String? = extras.getCharSequence(key)?.toString()

    private fun stagedUploads(): List<File> =
        File(appContext.cacheDir, "saved_uploads").listFiles().orEmpty().toList()

    private companion object {
        const val RECORDING_NAME = "Chat with HR.m4a"
        const val MARKER_ID = 1
    }
}
