package com.backrecorderapp.ui

import android.Manifest
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.UiDevice
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.service.recorder.FakeAudioRecorderFactory
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.awaitUntil
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.clearRecordedState
import com.backrecorderapp.testing.createNotificationChannels
import com.backrecorderapp.testing.stopRecordingAndSettle
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import javax.inject.Inject

/**
 * The happy path of first launch on a fresh install: cold start → `DisclaimerScreen` → accept →
 * `MainScreen` idle → record, and the disclaimer does not come back on the next launch.
 *
 * Preferences are **seeded, not wiped**: `preferencesDataStore` is a process-wide singleton with
 * its own cache, so writing through [AppPreferences] is the only way to be sure `NavGraph` sees
 * the value. The seed runs in a rule ordered before the compose rule because that rule is what
 * launches the activity, and `NavGraph` fixes its start destination on first composition — seeding
 * from `@Before` is already too late and the test would silently start on `MainScreen`. See
 * `ComposeHarnessSmokeTest` for the canonical rule shape.
 *
 * Permissions are granted **before** the activity launches, with [GrantPermissionRule]. That is
 * not just convenience: granting `RECORD_AUDIO` to an already-running process makes the platform
 * SIGKILL it, and under instrumentation that is the test run. Driving the real dialogs is
 * therefore only viable when declining, which is [FirstLaunchPermissionDeniedTest]'s job — that
 * class is what proves both permissions are actually requested. These grants cannot leak into it,
 * because the orchestrator clears package data between tests.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class FirstLaunchFlowTest {

    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var segmentDao: SegmentDao
    @Inject lateinit var recorderFactory: FakeAudioRecorderFactory

    private val preferences = PreferenceSnapshot()

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS
    )

    /**
     * Injects, and cleans up. See [cleanUpRule] for why it sits outside the seeding rule.
     *
     * This test records for real through the UI, so it leaves segment rows and cache files behind
     * like any other recording test — the recorders are waited out before the cache is cleared, or
     * the clear races a segment the service is still finalizing.
     */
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
    val firstLaunchState = object : ExternalResource() {
        override fun before() {
            createNotificationChannels()
            runBlocking {
                preferences.capture(
                    appPreferences.disclaimerAccepted,
                    appPreferences::setDisclaimerAccepted
                )
                appPreferences.setDisclaimerAccepted(false)
                preferences.capture(
                    appPreferences.privacyChoicesMade,
                    appPreferences::setPrivacyChoicesMade
                )
                appPreferences.setPrivacyChoicesMade(false)
            }
        }
    }

    @get:Rule(order = 4)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun firstLaunchGoesDisclaimerThenMainScreenAndRecordsOncePermissionsAreHeld() {
        FirstLaunchScreens.acceptDisclaimer(composeRule)
        FirstLaunchScreens.allowDiagnosticsAndContinue(composeRule)
        FirstLaunchScreens.awaitIdleMainScreen(composeRule)

        awaitAcceptancePersisted()
        assertOnlyDiagnosticsAllowed()
        FirstLaunchScreens.startRecording(composeRule)
        FirstLaunchScreens.stopRecording(composeRule)
        assertDisclaimerSurvivesRecreation()
    }

    /**
     * Back on the main screen leaves the app: neither first-launch step, nor a second main screen,
     * is waiting underneath (#213).
     *
     * "Left" is read off the activity's state, since Android 12 and later move the task to the
     * background where older versions destroy the activity. Any screen left on the back stack would
     * take the press instead and keep the activity resumed.
     */
    @Test
    fun backAfterFirstLaunchLeavesTheAppAndReopeningShowsTheMainScreen() {
        FirstLaunchScreens.acceptDisclaimer(composeRule)
        FirstLaunchScreens.continueWithDefaultPrivacyChoices(composeRule)
        FirstLaunchScreens.awaitIdleMainScreen(composeRule)

        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
        runBlocking {
            awaitUntil("Back on the main screen did not leave the app") {
                !composeRule.activityRule.scenario.state.isAtLeast(Lifecycle.State.STARTED)
            }
        }

        val launcherTap = checkNotNull(
            appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)
        )
        appContext.startActivity(launcherTap)

        // Through appContext: the rule's own activity is gone where Back destroys it. No root is
        // required, or a relaunch slower than Compose's own 2 s wait for one would throw.
        composeRule.waitUntil(timeoutMillis = FirstLaunchScreens.AWAIT_TIMEOUT_MS) {
            composeRule.onAllNodesWithText(appContext.getString(R.string.start_recording))
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        listOf(R.string.disclaimer_title, R.string.privacy_title).forEach {
            composeRule.onNodeWithText(appContext.getString(it)).assertDoesNotExist()
        }
    }

    @Test
    fun aNotificationTapDoesNotSkipTheDisclaimer() {
        FirstLaunchScreens.awaitDisclaimer(composeRule)

        NotificationTaps.tapAndAwaitDelivery(composeRule)

        FirstLaunchScreens.awaitDisclaimer(composeRule)
    }

    /**
     * The privacy step navigates only once its write has returned, so these are already on disk:
     * answered, and diagnostics on although its switch was never touched (#152).
     */
    private fun assertOnlyDiagnosticsAllowed() = runBlocking {
        assertTrue(appPreferences.privacyChoicesMade.first())
        assertTrue(appPreferences.diagnosticsConsent.first())
    }

    /**
     * `acceptDisclaimer()` navigates synchronously while the view model writes the preference on
     * its own scope, so reaching `MainScreen` does not imply the write landed.
     */
    private fun awaitAcceptancePersisted() {
        try {
            composeRule.waitUntil(timeoutMillis = FirstLaunchScreens.AWAIT_TIMEOUT_MS) {
                runBlocking { appPreferences.disclaimerAccepted.first() }
            }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("disclaimerAccepted was never persisted after accepting", e)
        }
    }

    /**
     * The disclaimer must not come back once accepted. Be precise about how much this proves:
     * `recreate()` is a configuration-change style restart, so the activity is rebuilt but the
     * `ViewModelStore` is retained and `NavHost` restores its saved back stack — it shows the
     * screen survives recreation, not that a **cold** start re-decides correctly.
     *
     * The cold-start half is [ReturningLaunchFlowTest], which launches a fresh process against a
     * store that already has the acceptance in it. Splitting it that way is forced rather than
     * chosen: the orchestrator clears package data between tests, so no single test can both
     * accept through the UI and then cold-start with that acceptance still on disk.
     */
    private fun assertDisclaimerSurvivesRecreation() {
        composeRule.activityRule.scenario.recreate()

        FirstLaunchScreens.awaitMainScreen(composeRule)
        FirstLaunchScreens.assertNoDisclaimer(composeRule)
    }
}
