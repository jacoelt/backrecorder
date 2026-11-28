package com.backrecorderapp.data.preferences

import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.retryWhen
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The two privacy choices made on first launch and changeable in Settings (#129): *diagnostics*
 * (crash and error reports) and *marketing measurement* (install attribution, #130). Both default
 * to off, and declining either never limits a feature.
 *
 * The consent flows read as denied when DataStore cannot be read, for the reason
 * [ComplimentaryAccessStore] spells out: they are collected on the application scope, where an
 * uncaught throw kills the process, and a bare `catch` would end that collection for good, so a
 * later change in Settings would silently stop taking effect.
 */
@Singleton
class ConsentRepository @Inject constructor(
    private val appPreferences: AppPreferences
) {
    private companion object {
        const val TAG = "ConsentRepository"
        const val READ_RETRIES = 3L
        const val READ_RETRY_DELAY_MS = 1_000L
    }

    val diagnostics: Flow<Boolean> = appPreferences.diagnosticsConsent.deniedOnReadFailure()

    val marketing: Flow<Boolean> = appPreferences.marketingConsent.deniedOnReadFailure()

    val choicesMade: Flow<Boolean> = appPreferences.privacyChoicesMade

    suspend fun saveChoices(diagnostics: Boolean, marketing: Boolean) =
        appPreferences.setPrivacyChoices(diagnostics = diagnostics, marketing = marketing)

    suspend fun setDiagnostics(consent: Boolean) = appPreferences.setDiagnosticsConsent(consent)

    suspend fun setMarketing(consent: Boolean) = appPreferences.setMarketingConsent(consent)

    private fun Flow<Boolean>.deniedOnReadFailure(): Flow<Boolean> = this
        .retryWhen { e, attempt ->
            (e is IOException && attempt < READ_RETRIES).also { retrying ->
                if (retrying) delay(READ_RETRY_DELAY_MS)
            }
        }
        .catch { e ->
            if (e !is IOException) throw e
            Log.e(TAG, "Could not read privacy consent; treating it as denied", e)
            emit(false)
        }
        .distinctUntilChanged()
}
