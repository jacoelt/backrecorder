package com.backrecorderapp.ui

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.billing.FakeBillingRepository
import com.backrecorderapp.data.billing.SubscriptionStatus
import com.backrecorderapp.data.cloud.CloudSyncManager
import com.backrecorderapp.data.cloud.DriveAuthManager
import com.backrecorderapp.data.cloud.FakeDriveAuthorizationClient
import com.backrecorderapp.data.cloud.FakeDriveServer
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.CloudUploadMode
import com.backrecorderapp.di.AppPreferencesDataStore
import com.backrecorderapp.di.AppPreferencesDataStoreModule
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.STATE_TIMEOUT_MS
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.createNotificationChannels
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.UninstallModules
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import java.io.IOException
import javax.inject.Inject

/**
 * What the settings screen shows when a change cannot be saved (#97), and that the same changes
 * go through without a word when it can.
 *
 * The store is the app's real one behind [RefusingDataStore], so "still selected" is what the
 * screen reads back from DataStore rather than something a fake remembers.
 */
@HiltAndroidTest
@UninstallModules(AppPreferencesDataStoreModule::class)
@RunWith(AndroidJUnit4::class)
class SettingNotSavedFlowTest {

    private val store = RefusingDataStore(
        AppPreferencesDataStoreModule.provideAppPreferencesDataStore(appContext)
    )

    @BindValue
    @JvmField
    @field:AppPreferencesDataStore
    val boundStore: DataStore<Preferences> = store

    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var billing: FakeBillingRepository
    @Inject lateinit var driveAuthorization: FakeDriveAuthorizationClient
    @Inject lateinit var server: FakeDriveServer
    @Inject lateinit var driveAuthManager: DriveAuthManager
    @Inject lateinit var cloudSyncManager: CloudSyncManager

    private val preferences = PreferenceSnapshot()

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val cleanUpAfterwards = cleanUpRule(hiltRule) {
        // First: signing out and restoring the preferences are writes too.
        store.refuseWrites = false
        cloudSyncManager.stopSync()
        runBlocking { driveAuthManager.signOut() }
        server.stop()
        server.reset()
        driveAuthorization.reset()
        runBlocking { preferences.restoreAll() }
    }

    @get:Rule(order = 2)
    val seedPreferences = object : ExternalResource() {
        override fun before() {
            createNotificationChannels()
            server.start()
            billing.setStatus(SubscriptionStatus.ACTIVE)
            // With a grant and no recorded disconnect, opening Settings connects Drive by itself.
            // Without a connected account, turning uploads on would raise the sign-in error.
            driveAuthorization.grantAccess()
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
                    appPreferences.driveDisconnected,
                    appPreferences::setDriveDisconnected
                )
                appPreferences.setDisclaimerAccepted(true)
                appPreferences.setPrivacyChoicesMade(true)
                appPreferences.setCloudUploadMode(CloudUploadMode.OFF)
                appPreferences.setDriveDisconnected(false)
            }
        }
    }

    @get:Rule(order = 3)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun anUnsavedOffModeIsReportedAndTheOldModeStaysSelected() {
        runBlocking { appPreferences.setCloudUploadMode(CloudUploadMode.WIFI_ONLY) }
        openSettingsWithDriveConnected()
        awaitSelected(R.string.settings_cloud_wifi_only)

        store.refuseWrites = true
        tap(R.string.settings_cloud_off)

        awaitText(R.string.settings_not_saved)
        composeRule.onNodeWithText(string(R.string.settings_not_saved)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.ok)).performClick()
        composeRule.waitForIdle()

        assertNoDialog()
        uploadOption(R.string.settings_cloud_wifi_only).performScrollTo().assertIsSelected()
        uploadOption(R.string.settings_cloud_off).assertIsNotSelected()
    }

    @Test
    fun anUnsavedDisconnectIsReportedAndStillDisconnects() {
        openSettingsWithDriveConnected()

        store.refuseWrites = true
        tap(R.string.settings_drive_disconnect)

        awaitText(R.string.settings_drive_not_connected)
        awaitText(R.string.settings_not_saved)
        composeRule.onNodeWithText(string(R.string.settings_not_saved)).assertIsDisplayed()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(string(R.string.settings_drive_not_connected)).assertExists()
        composeRule.onAllNodesWithText(string(R.string.settings_drive_connected))
            .assertCountEquals(0)
    }

    @Test
    fun aSavedUploadModeRaisesNoDialogAndIsStillSelectedOnAFreshScreen() {
        openSettingsWithDriveConnected()

        listOf(
            R.string.settings_cloud_wifi_only to CloudUploadMode.WIFI_ONLY,
            R.string.settings_cloud_always to CloudUploadMode.ALWAYS_ON,
            R.string.settings_cloud_off to CloudUploadMode.OFF
        ).forEach { (option, mode) ->
            tap(option)
            awaitSelected(option)
            composeRule.waitForIdle()
            assertNoDialog()

            // Leaving pops the back-stack entry, so what comes back is a new view model.
            composeRule.onNodeWithContentDescription("Back").performClick()
            openSettingsWithDriveConnected()

            awaitSelected(option)
            assertNoDialog()
            check(runBlocking { appPreferences.cloudUploadMode.first() } == mode) {
                "$mode was selected on screen but not stored"
            }
        }
    }

    @Test
    fun openingSettingsConnectsWhenTheAccountCannotBeSavedAndSavesItNextTime() {
        store.refuseWrites = true
        openSettingsWithDriveConnected()
        composeRule.waitForIdle()
        assertNoDialog()
        check(pinnedAccount() == null) { "The account was saved, so no write was refused" }

        store.refuseWrites = false
        composeRule.onNodeWithContentDescription("Back").performClick()
        openSettingsWithDriveConnected()

        awaitPinnedAccount(FakeDriveServer.DEFAULT_ACCOUNT_ID)
    }

    @Test
    fun anotherAccountConnectsAfterADisconnectThatCouldNotBeSaved() {
        openSettingsWithDriveConnected()
        awaitPinnedAccount(FakeDriveServer.DEFAULT_ACCOUNT_ID)

        store.refuseWrites = true
        tap(R.string.settings_drive_disconnect)
        awaitText(R.string.settings_drive_not_connected)
        awaitText(R.string.settings_not_saved)
        composeRule.onNodeWithText(string(R.string.ok)).performClick()
        composeRule.waitForIdle()
        assertNoDialog()
        check(pinnedAccount() == FakeDriveServer.DEFAULT_ACCOUNT_ID) {
            "The old account was forgotten on disk, so no write was refused"
        }

        store.refuseWrites = false
        server.switchAccount("fake-account-2", "second@example.com")
        tap(R.string.settings_drive_connect)

        awaitText(R.string.settings_drive_connected)
        awaitPinnedAccount("fake-account-2")
        composeRule.waitForIdle()
        assertNoDialog()
    }

    @Test
    fun connectingWithUnsavedChangesIsReportedAndStillConnects() {
        openSettingsAfterARecordedDisconnect()

        store.refuseWrites = true
        tap(R.string.settings_drive_connect)

        awaitText(R.string.settings_drive_connected)
        awaitNotSavedDialog()
    }

    @Test
    fun turningUploadsOnWithUnsavedChangesIsReportedAndStillConnects() {
        openSettingsAfterARecordedDisconnect()

        store.refuseWrites = true
        tap(R.string.settings_cloud_always)

        awaitText(R.string.settings_drive_connected)
        awaitNotSavedDialog()
    }

    @Test
    fun anApprovedConsentStillConnectsWhenTheAccountCannotBeSaved() {
        driveAuthorization.requireConsent()
        openSettingsAfterARecordedDisconnect()

        store.refuseWrites = true
        tap(R.string.settings_drive_connect)

        awaitText(R.string.settings_drive_connected)
        awaitNotSavedDialog()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText(string(R.string.settings_drive_sign_in_failed))
            .assertCountEquals(0)
        check(pinnedAccount() == null) { "The account was saved, so no write was refused" }
    }

    private fun awaitNotSavedDialog() {
        awaitText(R.string.settings_not_saved)
        composeRule.onNodeWithText(string(R.string.settings_not_saved)).assertIsDisplayed()
    }

    private fun pinnedAccount(): String? = runBlocking { appPreferences.driveAccountId.first() }

    private fun awaitPinnedAccount(accountId: String) =
        composeRule.waitUntil(timeoutMillis = STATE_TIMEOUT_MS) { pinnedAccount() == accountId }

    private fun string(id: Int) = composeRule.activity.getString(id)

    // While the consent screen covers the app there is no Compose root, and requiring one fails
    // after 2 s rather than at this timeout.
    private fun awaitText(id: Int) = composeRule.waitUntil(timeoutMillis = STATE_TIMEOUT_MS) {
        composeRule.onAllNodesWithText(string(id))
            .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    }

    /** A recorded disconnect is what keeps Settings from connecting Drive as it opens. */
    private fun openSettingsAfterARecordedDisconnect() {
        runBlocking { appPreferences.setDriveDisconnected(true) }
        openSettings()
        awaitText(R.string.settings_drive_not_connected)
    }

    private fun openSettingsWithDriveConnected() {
        openSettings()
        // Waited for before returning: adopting the grant pins the account, which is a write of its
        // own and must land before writes start being refused.
        awaitText(R.string.settings_drive_connected)
    }

    private fun openSettings() {
        composeRule.waitUntil(timeoutMillis = STATE_TIMEOUT_MS) {
            composeRule.onAllNodesWithContentDescription("Settings")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription("Settings").performClick()
    }

    private fun tap(id: Int) {
        composeRule.onNodeWithText(string(id)).performScrollTo().performClick()
    }

    private fun radioOf(option: Int) = isSelectable() and hasParent(hasText(string(option)))

    private fun uploadOption(option: Int): SemanticsNodeInteraction =
        composeRule.onNode(radioOf(option))

    private fun awaitSelected(option: Int) = composeRule.waitUntil(timeoutMillis = STATE_TIMEOUT_MS) {
        composeRule.onAllNodes(radioOf(option) and isSelected()).fetchSemanticsNodes().isNotEmpty()
    }

    private fun assertNoDialog() = composeRule.onAllNodes(isDialog()).assertCountEquals(0)
}

/** The app's own store, until [refuseWrites] makes every write fail the way a full disk does. */
private class RefusingDataStore(
    private val real: DataStore<Preferences>
) : DataStore<Preferences> by real {

    @Volatile
    var refuseWrites = false

    override suspend fun updateData(
        transform: suspend (t: Preferences) -> Preferences
    ): Preferences {
        if (refuseWrites) throw IOException("No space left on device")
        return real.updateData(transform)
    }
}
