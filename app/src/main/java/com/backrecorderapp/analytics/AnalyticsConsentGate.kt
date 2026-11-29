package com.backrecorderapp.analytics

import android.util.Log
import com.backrecorderapp.data.preferences.ConsentRepository
import com.backrecorderapp.di.ApplicationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Makes analytics follow the stored marketing-measurement consent, at launch and on every change,
 * as [com.backrecorderapp.diagnostics.DiagnosticsConsentGate] does for crash reports.
 */
@Singleton
class AnalyticsConsentGate @Inject constructor(
    private val consentRepository: ConsentRepository,
    private val tracker: AnalyticsTracker,
    @ApplicationScope private val scope: CoroutineScope
) {
    private companion object {
        const val TAG = "AnalyticsConsentGate"
    }

    fun start() {
        scope.launch {
            consentRepository.marketing.collect { consent ->
                runCatching { tracker.setCollectionEnabled(consent) }
                    .onFailure { Log.w(TAG, "Could not apply marketing consent", it) }
            }
        }
    }
}
