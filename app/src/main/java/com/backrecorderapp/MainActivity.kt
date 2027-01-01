package com.backrecorderapp

import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.app.NotificationManagerCompat
import com.backrecorderapp.data.billing.BillingRepository
import com.backrecorderapp.notification.ACTION_RESUME_RECORDING
import com.backrecorderapp.notification.ACTION_SELECT_EXPIRING_AUDIO
import com.backrecorderapp.notification.EXTRA_SHOW_MAIN_SCREEN
import com.backrecorderapp.notification.RECORDING_INTERRUPTED_NOTIFICATION_ID
import com.backrecorderapp.retention.ExpiringAudioRequest
import com.backrecorderapp.service.ResumeRecordingRequest
import com.backrecorderapp.ui.navigation.MainScreenRequest
import com.backrecorderapp.ui.navigation.NavGraph
import com.backrecorderapp.ui.theme.BackRecorderTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var billingRepository: BillingRepository
    @Inject lateinit var expiringAudioRequest: ExpiringAudioRequest
    @Inject lateinit var resumeRecordingRequest: ResumeRecordingRequest
    @Inject lateinit var mainScreenRequest: MainScreenRequest

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A re-created activity still holds the intent it was launched with, already handled.
        if (savedInstanceState == null) handleIntent(intent)
        enableEdgeToEdge()
        setContent {
            BackRecorderTheme {
                NavGraph(mainScreenRequest)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        // Recents relaunches a dead task with the intent that started it, long after the tap.
        val fromHistory = (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (fromHistory) return
        if (intent?.asksForMainScreen() == true) mainScreenRequest.request()
        when (intent?.action) {
            ACTION_SELECT_EXPIRING_AUDIO -> expiringAudioRequest.request()
            ACTION_RESUME_RECORDING -> {
                // This activity is exported, so any app can send the action; only our own notice,
                // still on screen, can be the tap that asked to start the microphone.
                val offered = getSystemService(NotificationManager::class.java).activeNotifications
                    .any { it.id == RECORDING_INTERRUPTED_NOTIFICATION_ID }
                if (!offered) return
                // An action button, unlike the content tap, does not auto-cancel its notification.
                NotificationManagerCompat.from(this).cancel(RECORDING_INTERRUPTED_NOTIFICATION_ID)
                resumeRecordingRequest.request()
            }
        }
    }

    // This activity is exported, and reading one extra can unparcel them all: another app's intent
    // holding a class this one does not know must not take the process, and a recording, with it.
    private fun Intent.asksForMainScreen(): Boolean = try {
        getBooleanExtra(EXTRA_SHOW_MAIN_SCREEN, false)
    } catch (e: RuntimeException) {
        false
    }

    // A subscription changed in the Play Store is invisible to a process that already resolved
    // entitlement, so coming back to the app is when to ask again (#88).
    override fun onStart() {
        super.onStart()
        billingRepository.refreshEntitlement()
    }
}
