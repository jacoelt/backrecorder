package com.backrecorderapp.ui

import android.Manifest
import android.app.NotificationManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.billing.FakeBillingRepository
import com.backrecorderapp.data.billing.SubscriptionStatus
import com.backrecorderapp.data.cloud.CloudSyncManager
import com.backrecorderapp.data.cloud.DriveAuthManager
import com.backrecorderapp.data.cloud.DriveCloudStorage
import com.backrecorderapp.data.cloud.FakeDriveAuthorizationClient
import com.backrecorderapp.data.cloud.FakeDriveServer
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.CloudUploadMode
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.createNotificationChannels
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import javax.inject.Inject

/**
 * The "Recordings Recovered" notice a rescue of old Drive files posts leads to the main screen,
 * where the folder is named, even when the user left Settings open (#190, #288).
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class RecoveryNoticeTapTest {

    @Inject lateinit var server: FakeDriveServer
    @Inject lateinit var authorizationClient: FakeDriveAuthorizationClient
    @Inject lateinit var billing: FakeBillingRepository
    @Inject lateinit var driveAuthManager: DriveAuthManager
    @Inject lateinit var driveCloudStorage: DriveCloudStorage
    @Inject lateinit var cloudSyncManager: CloudSyncManager
    @Inject lateinit var appPreferences: AppPreferences

    private val preferences = PreferenceSnapshot()

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val permissionRule: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)

    @get:Rule(order = 2)
    val cleanUpAfterwards = cleanUpRule(hiltRule) {
        cloudSyncManager.stopSync()
        server.stop()
        server.reset()
        authorizationClient.reset()
        billing.setUnresolved()
        appContext.getSystemService(NotificationManager::class.java).cancelAll()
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
                preferences.capture(
                    appPreferences.pendingRecoveryFolder,
                    appPreferences::setPendingRecoveryFolder
                )
                appPreferences.setDisclaimerAccepted(true)
                appPreferences.setPrivacyChoicesMade(true)
                appPreferences.setCloudUploadMode(CloudUploadMode.ALWAYS_ON)
                appPreferences.setPendingRecoveryFolder(null)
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
    fun tappingTheRecoveredNoticeInSettingsShowsTheMainScreen() {
        FirstLaunchScreens.awaitMainScreen(composeRule)
        composeRule.onNodeWithContentDescription("Settings").performClick()
        awaitShown(R.string.settings_cloud_storage, shown = true)
        awaitShown(R.string.disclaimer_reminder, shown = false)

        rescueOldDriveFiles()
        val notice = NotificationTaps.awaitPosted(
            appContext.getString(R.string.recovery_notification_title),
            LOOP_TIMEOUT_MS
        )
        assertTrue("Settings closed before the tap", isShown(R.string.settings_cloud_storage))

        NotificationTaps.tapAndAwaitDelivery(composeRule, notice.contentIntent)

        FirstLaunchScreens.awaitMainScreen(composeRule)
        awaitShown(R.string.settings_cloud_storage, shown = false)
    }

    private fun rescueOldDriveFiles() {
        val folders = runBlocking { requireNotNull(driveCloudStorage.ensureFolderStructure()) }
        val now = System.currentTimeMillis()
        // Past the 72h limit and over an hour apart, so they are rescued and announced, not deleted.
        listOf(96, 94).forEach { hoursAgo ->
            server.seedFile("stale-$hoursAgo.m4a", folders.stagingId, now - hoursAgo * HOUR_MS)
        }
        cloudSyncManager.startSync()
    }

    private fun awaitShown(text: Int, shown: Boolean) =
        composeRule.waitUntil(
            "\"${appContext.getString(text)}\" to be ${if (shown) "shown" else "gone"}",
            FirstLaunchScreens.AWAIT_TIMEOUT_MS
        ) { isShown(text) == shown }

    private fun isShown(text: Int): Boolean =
        composeRule.onAllNodesWithText(appContext.getString(text))
            .fetchSemanticsNodes().isNotEmpty()

    private companion object {
        const val HOUR_MS = 60 * 60 * 1000L

        /** One failed sync tick alone waits 60 s. */
        const val LOOP_TIMEOUT_MS = 90_000L
    }
}
