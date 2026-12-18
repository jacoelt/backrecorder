package com.backrecorderapp.data.preferences

import android.util.Log
import com.backrecorderapp.util.retryIndefinitely
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The privacy choice made on first launch and changeable in Settings (#129): *diagnostics*, crash
 * and error reports. It defaults to off, and declining it never limits a feature.
 *
 * The consent flow reads as denied when DataStore cannot be read, for the reason
 * [ComplimentaryAccessStore] spells out: it is collected on the application scope, where an
 * uncaught throw kills the process. The degraded value does not end the collection, though -
 * [retryIndefinitely] keeps re-subscribing behind it, because a gate that stopped reading would
 * leave a later change in Settings silently without effect until the app was restarted.
 */
@Singleton
class ConsentRepository @Inject constructor(
    private val appPreferences: AppPreferences
) {
    private companion object {
        const val TAG = "ConsentRepository"
    }

    val diagnostics: Flow<Boolean> = appPreferences.diagnosticsConsent
        .retryIndefinitely(
            retryable = { it is IOException },
            onPersistentFailure = { e ->
                Log.e(TAG, "Could not read privacy consent; treating it as denied", e)
                emit(false)
            }
        )
        .distinctUntilChanged()

    val choicesMade: Flow<Boolean> = appPreferences.privacyChoicesMade

    suspend fun saveChoices(diagnostics: Boolean) = appPreferences.setPrivacyChoices(diagnostics)

    suspend fun setDiagnostics(consent: Boolean) = appPreferences.setDiagnosticsConsent(consent)
}
