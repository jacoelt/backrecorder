package com.backrecorderapp.diagnostics

import android.util.Log
import com.backrecorderapp.data.preferences.ConsentRepository
import com.backrecorderapp.di.ApplicationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Makes crash collection follow the stored diagnostics consent: once at launch and again on every
 * change, so a choice made in Settings applies without a restart. Until the first read lands,
 * the manifest's `firebase_crashlytics_collection_enabled=false` is what holds.
 */
@Singleton
class DiagnosticsConsentGate @Inject constructor(
    private val consentRepository: ConsentRepository,
    private val crashReporter: CrashReporter,
    @ApplicationScope private val scope: CoroutineScope
) {
    private companion object {
        const val TAG = "DiagnosticsConsentGate"
    }

    fun start() {
        scope.launch {
            consentRepository.diagnostics.collect { consent ->
                // The application scope has no exception handler, so a throw out of the SDK here
                // would take the process down on every launch.
                runCatching { crashReporter.setCollectionEnabled(consent) }
                    .onFailure { Log.w(TAG, "Could not apply diagnostics consent", it) }
            }
        }
    }
}
