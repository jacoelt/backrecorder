package com.backrecorderapp.ui

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasStateDescription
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
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.STATE_TIMEOUT_MS
import com.backrecorderapp.testing.awaitUntil
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.createNotificationChannels
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import java.io.IOException
import javax.inject.Inject

/**
 * Connecting Drive from the settings screen (#102) and disconnecting it (#142), against the real
 * Hilt graph with only the Play Services grant and the Drive backend faked.
 *
 * What no JVM test reaches: that a tap on the real button drives the real `DriveAuthManager`
 * through its session lock and identity lookup and comes back with the row changed — the whole
 * of what #102 reported as doing nothing. It also pins #80's promotion, since the two are one
 * action for the user: connecting *is* the request to upload, so `OFF` must not survive it.
 *
 * Billing is held at ACTIVE rather than complimentary: the diagnosis established that entitlement
 * is not what distinguishes the broken case, and a paid subscriber is the path with more of the
 * gate behind it.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class DriveConnectFlowTest {

    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var billing: FakeBillingRepository
    @Inject lateinit var driveAuthorization: FakeDriveAuthorizationClient
    @Inject lateinit var server: FakeDriveServer
    @Inject lateinit var driveAuthManager: DriveAuthManager
    @Inject lateinit var cloudSyncManager: CloudSyncManager
    @Inject @AppPreferencesDataStore lateinit var store: DataStore<Preferences>

    private val preferences = PreferenceSnapshot()

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    /**
     * The grant, the session and the sync loop all outlive this class — `FakeCloudModule` installs
     * the Drive fakes for every instrumented test — so a connect left standing would hand an
     * unrelated later test a Drive account it never asked for, and leave its loop polling a server
     * that has stopped. The orchestrator's `clearPackageData` hides that today; it should not be
     * the only thing that does.
     */
    @get:Rule(order = 1)
    val cleanUpAfterwards = cleanUpRule(hiltRule) {
        cloudSyncManager.stopSync()
        // signOut is not cancellable, so a timeout here could not cut it short. The wait is
        // bounded by the manager's own limits on whatever holds the session lock.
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
            // Without this the factory's root URL is still port 0, so the real identity lookup
            // the connect performs would hit nothing and the pin path would never run.
            server.start()
            billing.setStatus(SubscriptionStatus.ACTIVE)
            runBlocking {
                preferences.capture(
                    appPreferences.disclaimerAccepted,
                    appPreferences::setDisclaimerAccepted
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
                preferences.capture(appPreferences.privacyChoicesMade, appPreferences::setPrivacyChoicesMade)
                appPreferences.setPrivacyChoicesMade(true)
                appPreferences.setCloudUploadMode(CloudUploadMode.OFF)
                // Seeded so the screen's init-time restoreSession() is skipped: this test is
                // about what the tap does, and an unrelated grant restore racing it would make
                // the row's change ambiguous about which call produced it.
                appPreferences.setDriveDisconnected(true)
            }
        }
    }

    @get:Rule(order = 3)
    val composeRule = createAndroidComposeRule<MainActivity>()

    private fun string(id: Int) = composeRule.activity.getString(id)

    private fun openSettings() {
        composeRule.waitUntil(timeoutMillis = 30_000) {
            composeRule.onAllNodesWithContentDescription("Settings")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription("Settings").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(string(R.string.settings_cloud_storage))
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun goBack() {
        composeRule.onNodeWithContentDescription("Back").performClick()
    }

    private fun awaitNode(matcher: SemanticsMatcher, timeoutMillis: Long = STATE_TIMEOUT_MS) {
        composeRule.waitUntil("a node where ${matcher.description}", timeoutMillis) {
            composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitText(id: Int) = awaitNode(hasText(string(id)))

    private fun tap(id: Int) {
        composeRule.onNodeWithText(string(id)).performScrollTo().performClick()
    }

    /** The radio button is a node of its own beside the title, inside the option's row. */
    private fun awaitUploadModeShown(title: Int) =
        awaitNode(isSelectable() and isSelected() and hasParent(hasText(string(title))))

    private fun assertNoDialog() {
        composeRule.waitForIdle()
        composeRule.onAllNodes(isDialog()).assertCountEquals(0)
    }

    /** Waits for the pin too, since a revocation names the account only once it is known. */
    private fun connectFromSettings() {
        driveAuthorization.grantAccess()
        tap(R.string.settings_drive_connect)
        awaitText(R.string.settings_drive_connected)
        awaitUploadModeShown(R.string.settings_cloud_wifi_only)
        runBlocking {
            awaitUntil("the Drive account was never pinned") {
                appPreferences.driveAccountId.first() == FakeDriveServer.DEFAULT_ACCOUNT_ID
            }
        }
    }

    private fun assertDisconnectedInSettings() {
        awaitText(R.string.settings_drive_not_connected)
        composeRule.onNodeWithText(string(R.string.settings_drive_connect)).assertIsEnabled()
        awaitUploadModeShown(R.string.settings_cloud_off)
        // The last thing a disconnect writes, so any failed write has raised its dialog by now.
        runBlocking {
            awaitUntil("the Drive account was never forgotten") {
                appPreferences.driveAccountId.first() == null
            }
        }
        assertNoDialog()
    }

    /** Runs [block] with every preference write queued, as on a slow disk. */
    private fun whileStoreIsBusy(block: () -> Unit) = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val slowWrite = launch(Dispatchers.IO) {
            store.updateData {
                started.complete(Unit)
                finish.await()
                it
            }
        }
        started.await()
        try {
            block()
        } finally {
            finish.complete(Unit)
        }
        slowWrite.join()
    }

    private fun assertRevokedOnce() {
        composeRule.waitUntil("the revocation", 10_000) {
            driveAuthorization.revokedAccounts().isNotEmpty()
        }
        assertEquals(
            listOf<String?>(FakeDriveServer.DEFAULT_ACCOUNT_EMAIL),
            driveAuthorization.revokedAccounts()
        )
    }

    @Test
    fun connectingDriveFlipsTheRowAndTurnsUploadsOn() {
        openSettings()

        // Asserted rather than assumed: a grant leaking past clearPackageData would otherwise
        // make the wait below pass on a row that was already connected before the tap.
        composeRule.onNodeWithText(string(R.string.settings_drive_not_connected))
            .performScrollTo().assertIsDisplayed()

        driveAuthorization.grantAccess()
        composeRule.onNodeWithText(string(R.string.settings_drive_connect))
            .performScrollTo().performClick()

        composeRule.waitUntil(timeoutMillis = 30_000) {
            composeRule.onAllNodesWithText(string(R.string.settings_drive_connected))
                .fetchSemanticsNodes().isNotEmpty()
        }

        // Polled, not read once: the row follows `isAuthorized`, which is published a suspending
        // step before the upload mode is written, so a single read here can still see OFF.
        runBlocking {
            awaitUntil("cloud upload mode was not promoted off OFF") {
                appPreferences.cloudUploadMode.first() == CloudUploadMode.WIFI_ONLY
            }
            // The identity lookup really ran against the fake Drive and its answer was recorded.
            // Without this the row would flip and the mode promote identically on a lookup that
            // returned nothing at all, which is the one thing this test is placed here to see.
            // Polled because a slow lookup pins late, from the abandoned call.
            awaitUntil("the Drive account was never pinned") {
                appPreferences.driveAccountId.first() == FakeDriveServer.DEFAULT_ACCOUNT_ID
            }
        }

        awaitUploadModeShown(R.string.settings_cloud_wifi_only)
        assertNoDialog()
    }

    @Test
    fun disconnectingRevokesTheAccountAndStaysDisconnected() {
        openSettings()
        connectFromSettings()

        tap(R.string.settings_drive_disconnect)

        assertDisconnectedInSettings()
        assertRevokedOnce()

        // The fake still has its grant, so only the recorded disconnect stops the reopened
        // screen from restoring the account. That restore would land after the row is read.
        assertTrue(runBlocking { appPreferences.driveDisconnected.first() })
        goBack()
        openSettings()
        composeRule.onNodeWithText(string(R.string.settings_drive_not_connected))
            .performScrollTo().assertIsDisplayed()
    }

    @Test
    fun connectShowsItIsBusyUntilTheRevocationAnswers() {
        openSettings()
        connectFromSettings()
        val revocation = driveAuthorization.holdRevocations()
        try {
            tap(R.string.settings_drive_disconnect)
            composeRule.waitUntil("the revocation to start", 10_000) { revocation.reached }
            assertDisconnectedInSettings()
            val tokensBefore = driveAuthorization.issuedTokens()

            tap(R.string.settings_drive_connect)

            val busyConnect = hasText(string(R.string.settings_drive_connect)) and
                hasStateDescription(string(R.string.settings_drive_connecting))
            awaitNode(busyConnect, timeoutMillis = 10_000)
            // Nothing signals "still waiting", so a connect that does not wait is given time to
            // show itself.
            val connectedEarly = runCatching {
                composeRule.waitUntil(timeoutMillis = 2_000) {
                    driveAuthorization.issuedTokens() != tokensBefore
                }
            }.isSuccess
            assertFalse("Google was asked again before the revocation answered", connectedEarly)
            composeRule.onNode(busyConnect).assertIsNotEnabled()
        } finally {
            revocation.release()
        }
        awaitText(R.string.settings_drive_connected)
    }

    @Test
    fun leavingRightAfterDisconnectStillDisconnects() {
        openSettings()
        connectFromSettings()

        whileStoreIsBusy {
            tap(R.string.settings_drive_disconnect)
            goBack()
            composeRule.waitUntil("Settings to be gone", 10_000) {
                composeRule.onAllNodesWithText(string(R.string.settings_cloud_storage))
                    .fetchSemanticsNodes().isEmpty()
            }
        }

        assertRevokedOnce()
        openSettings()
        assertDisconnectedInSettings()
    }

    @Test
    fun disconnectingWhileGoogleIsUnreachableDisconnectsAndCanReconnect() {
        openSettings()
        connectFromSettings()
        driveAuthorization.failure = IOException("no network")

        tap(R.string.settings_drive_disconnect)

        assertRevokedOnce()
        assertDisconnectedInSettings()

        driveAuthorization.failure = null
        tap(R.string.settings_drive_connect)
        awaitText(R.string.settings_drive_connected)
        awaitUploadModeShown(R.string.settings_cloud_wifi_only)
        assertNoDialog()
    }
}
