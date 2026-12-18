package com.backrecorderapp

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.backrecorderapp.data.billing.BillingRepository
import com.backrecorderapp.notification.ACTION_SELECT_EXPIRING_AUDIO
import com.backrecorderapp.retention.ExpiringAudioRequest
import com.backrecorderapp.ui.navigation.NavGraph
import com.backrecorderapp.ui.theme.BackRecorderTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var billingRepository: BillingRepository
    @Inject lateinit var expiringAudioRequest: ExpiringAudioRequest

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A re-created activity still holds the intent it was launched with, already handled.
        if (savedInstanceState == null) handleIntent(intent)
        enableEdgeToEdge()
        setContent {
            BackRecorderTheme {
                NavGraph()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == ACTION_SELECT_EXPIRING_AUDIO) expiringAudioRequest.request()
    }

    // A subscription changed in the Play Store is invisible to a process that already resolved
    // entitlement, so coming back to the app is when to ask again (#88).
    override fun onStart() {
        super.onStart()
        billingRepository.refreshEntitlement()
    }
}
