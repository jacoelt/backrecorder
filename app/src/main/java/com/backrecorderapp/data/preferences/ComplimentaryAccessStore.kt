package com.backrecorderapp.data.preferences

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.backrecorderapp.di.ApplicationScope
import com.backrecorderapp.di.ComplimentaryAccessDataStore
import com.backrecorderapp.domain.ComplimentaryCodeValidator
import com.backrecorderapp.util.retryIndefinitely
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Why a redemption did not take. A failed *write* is kept apart from a refused code: telling
 * someone holding a valid code that it "was not recognised" sends them re-typing something that
 * will never work.
 */
enum class RedeemResult { ACCEPTED, REJECTED, STORAGE_FAILED }

/**
 * Whether this install has been granted complimentary premium access by redeeming a code (#98).
 *
 * Entitlement, never a billing status: spoofing `SubscriptionStatus.ACTIVE` would send
 * `updateSubscriptionStatus` hunting for a purchase token to acknowledge that does not exist, and
 * put these users on the same acknowledge-or-be-refunded path as real subscribers. The two terms
 * stay apart and are OR-ed in [com.backrecorderapp.domain.SubscriptionGate].
 *
 * What is stored is the **digest of the code that was redeemed**, not a bare flag, and every read
 * re-validates it. That is what lets a retired code actually revoke access on the installs that
 * already redeemed it - which is the only scenario the one-code-per-person split exists for.
 *
 * Takes its [DataStore] injected rather than reaching for a `Context` delegate, so all of that is
 * reachable from a JVM test with a temporary file.
 */
@Singleton
class ComplimentaryAccessStore @Inject constructor(
    @ComplimentaryAccessDataStore private val dataStore: DataStore<Preferences>,
    @ApplicationScope scope: CoroutineScope,
    private val validator: ComplimentaryCodeValidator
) {

    /**
     * A read failure degrades to "not granted" rather than propagating. DataStore emits an
     * IOException to its collectors on a corrupt or unreadable file, and this flow is both
     * collected on the never-cancelled application scope - which carries a `SupervisorJob` but no
     * exception handler, so an uncaught throw there kills the process on every launch - and
     * awaited by `SubscriptionGate.isPremium()`, which sits on the save path *outside*
     * `SaveRecordingUseCase.execute`'s error funnel.
     *
     * The degraded value must not *end* the collection (#189): [granted] is collected once for the
     * life of the process, so a terminal `catch` froze it at false - across a later successful
     * redeem, and after DataStore recovered - while [isGranted], which collects afresh, went on
     * answering true. The gate then granted saves while the settings card still read "Free plan".
     * [retryIndefinitely] emits the fallback and keeps re-subscribing behind it.
     */
    private val grantedFlow: Flow<Boolean> = dataStore.data
        .retryIndefinitely(
            retryable = { it is IOException },
            onPersistentFailure = { e ->
                Log.e(TAG, "Could not read the complimentary grant", e)
                emit(emptyPreferences())
            }
        )
        .map { prefs -> prefs[KEY_REDEEMED_DIGEST]?.let(validator::acceptsDigest) ?: false }

    /**
     * For rendering and for the resolve gate. Starts `false` and flips once DataStore answers,
     * which is why [isGranted] exists: a decision taken in that window must not read the seed.
     */
    val granted: StateFlow<Boolean> =
        grantedFlow.stateIn(scope, SharingStarted.Eagerly, false)

    suspend fun isGranted(): Boolean = grantedFlow.first()

    suspend fun redeem(code: String): RedeemResult {
        if (!validator.accepts(code)) return RedeemResult.REJECTED
        val digest = ComplimentaryCodeValidator.digestOf(code)
        return try {
            dataStore.edit { it[KEY_REDEEMED_DIGEST] = digest }
            RedeemResult.ACCEPTED
        } catch (e: IOException) {
            // Reported rather than thrown: this runs in a bare `viewModelScope` launch.
            Log.e(TAG, "Could not store the complimentary grant", e)
            RedeemResult.STORAGE_FAILED
        }
    }

    private companion object {
        const val TAG = "ComplimentaryAccess"
        val KEY_REDEEMED_DIGEST = stringPreferencesKey("complimentary_code_digest")
    }
}
