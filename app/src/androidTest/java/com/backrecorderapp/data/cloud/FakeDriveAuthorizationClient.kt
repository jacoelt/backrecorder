package com.backrecorderapp.data.cloud

import android.app.PendingIntent
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.api.services.drive.DriveScopes
import kotlinx.coroutines.CompletableDeferred
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Stands in for the Play Services Authorization API, which cannot complete a consent flow on a CI
 * emulator.
 *
 * Deliberately a *thin* double: it only decides what one `authorize` call hands back. Everything
 * the grant state machine does with that — the 45-minute token cache, the scope re-check, the
 * account pin, `grantGeneration` — stays in the real [DriveAuthManager], because those are the
 * behaviours the flow test exists to cover.
 *
 * Every call mints a **new** token, so a force-refresh is observable at the server as a different
 * bearer value rather than having to be inferred from call counts.
 */
@Singleton
class FakeDriveAuthorizationClient @Inject constructor() : DriveAuthorizationClient {

    private val counter = AtomicInteger(0)
    private val issued = Collections.synchronizedList(mutableListOf<String>())

    private val revoked = Collections.synchronizedList(mutableListOf<String?>())

    /** Scopes the grant reports. Narrow it to prove the manager refuses an insufficient grant. */
    @Volatile
    var grantedScopes: List<String> = listOf(DriveScopes.DRIVE_FILE)

    /** When set, every call fails with it, as a network error would. */
    @Volatile
    var failure: Exception? = null

    /**
     * Whether a grant exists at all. **False by default**, because this module is installed in
     * every instrumented test and a fresh install has no Drive grant — a fake that authorized on
     * demand would silently make unrelated tests see a connected account.
     */
    @Volatile
    private var granted: Boolean = false

    @Volatile
    private var consentRequired: Boolean = false

    @Volatile
    private var revocationHold: Hold? = null

    /** Parks the calls that reach it until [release], as a Play Services that never answers. */
    class Hold {
        private val released = CompletableDeferred<Unit>()

        @Volatile
        var reached = false
            private set

        fun release() {
            released.complete(Unit)
        }

        internal suspend fun park() {
            reached = true
            released.await()
        }
    }

    /** Every later `revokeAccess` is recorded, then waits on the hold. Release it in a `finally`. */
    fun holdRevocations(): Hold = Hold().also { revocationHold = it }

    /** Gives the fake a grant, so the next `authorize` succeeds. */
    fun grantAccess() {
        granted = true
    }

    /** Makes `authorize` ask for consent until [FakeConsentActivity] has approved it. */
    fun requireConsent() {
        consentRequired = true
    }

    fun issuedTokens(): List<String> = synchronized(issued) { issued.toList() }

    /**
     * Addresses whose grant was revoked, null where the request named none. Recorded rather than
     * applied to [granted]: the manager revokes in the background, so withdrawing the grant here
     * would race a test that calls [grantAccess] right after signing out.
     */
    fun revokedAccounts(): List<String?> = synchronized(revoked) { revoked.toList() }

    /** The token the manager is currently expected to be using. */
    fun currentToken(): String = checkNotNull(issuedTokens().lastOrNull()) {
        "No token has been issued yet — authorize() has not run since the last reset()"
    }

    fun reset() {
        counter.set(0)
        issued.clear()
        revoked.clear()
        grantedScopes = listOf(DriveScopes.DRIVE_FILE)
        failure = null
        granted = false
        consentRequired = false
        revocationHold?.release()
        revocationHold = null
    }

    override suspend fun authorize(request: AuthorizationRequest): AuthorizationResult {
        failure?.let { throw it }
        if (consentRequired) {
            return AuthorizationResult(null, null, null, emptyList(), null, consentScreen())
        }
        // The same shape an unreachable Play Services gives: DriveAuthManager reports Failed and
        // keeps the session it had, rather than claiming a grant nobody asked for.
        if (!granted) throw IOException("No Drive grant; call grantAccess() first")
        return grant()
    }

    private fun grant(): AuthorizationResult {
        val token = "fake-token-" + counter.incrementAndGet()
        issued += token
        return AuthorizationResult(
            null,
            token,
            null,
            grantedScopes,
            null,
            null
        )
    }

    private fun consentScreen(): PendingIntent {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val intent = Intent().setClassName(
            instrumentation.context.packageName,
            FakeConsentActivity::class.java.name
        )
        return PendingIntent.getActivity(
            instrumentation.targetContext,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE
        )
    }

    override suspend fun revokeAccess(request: RevokeAccessRequest) {
        revoked += request.account?.name
        revocationHold?.park()
        failure?.let { throw it }
    }

    override fun resultFromIntent(data: Intent): AuthorizationResult {
        check(data.getBooleanExtra(FakeConsentActivity.EXTRA_APPROVED, false)) {
            "This result did not come from FakeConsentActivity"
        }
        consentRequired = false
        granted = true
        return grant()
    }
}
