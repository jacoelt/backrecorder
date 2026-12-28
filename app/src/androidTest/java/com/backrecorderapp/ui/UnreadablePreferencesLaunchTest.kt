package com.backrecorderapp.ui

import android.Manifest
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.backrecorderapp.MainActivity
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.service.recorder.FakeAudioRecorderFactory
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.clearRecordedState
import com.backrecorderapp.testing.createNotificationChannels
import com.backrecorderapp.testing.stopRecordingAndSettle
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import javax.inject.Inject

/**
 * The app on a preferences file that cannot be parsed, which used to crash it as it opened (#213).
 *
 * No preference may be read or seeded before the activity launches, so there is no
 * `PreferenceSnapshot` here: DataStore caches the first good read for the life of the process, and
 * the damaged file would then never be looked at.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class UnreadablePreferencesLaunchTest {

    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var segmentDao: SegmentDao
    @Inject lateinit var recorderFactory: FakeAudioRecorderFactory

    private val preferencesFile
        get() = File(appContext.filesDir, "datastore/app_preferences.preferences_pb")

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
            preferencesFile.delete()
        }
    }

    @get:Rule(order = 3)
    val damagedPreferences = object : ExternalResource() {
        override fun before() {
            createNotificationChannels()
            preferencesFile.parentFile?.mkdirs()
            preferencesFile.writeBytes(ByteArray(64) { 0xFF.toByte() })
        }
    }

    @get:Rule(order = 4)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun aDamagedPreferencesFileStillOpensTheAppAndRecords() {
        FirstLaunchScreens.acceptDisclaimer(composeRule)
        FirstLaunchScreens.continueWithDefaultPrivacyChoices(composeRule)
        FirstLaunchScreens.awaitIdleMainScreen(composeRule)

        FirstLaunchScreens.startRecording(composeRule)
        recorderFactory.awaitRecorder(index = 0)
        FirstLaunchScreens.stopRecording(composeRule)

        assertPreferencesNeverBecameReadable()
    }

    /** Without this, a file DataStore could read would pass as an ordinary first launch. */
    private fun assertPreferencesNeverBecameReadable() {
        assertThrows(IOException::class.java) {
            runBlocking { appPreferences.diagnosticsConsent.first() }
        }
    }
}
