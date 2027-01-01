package com.backrecorderapp.data.cloud

import android.accounts.Account
import android.app.PendingIntent
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.di.ApplicationScope
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.api.Scope
import com.google.api.client.http.HttpRequestInitializer
import com.google.api.services.drive.Drive
import com.google.api.services.drive.DriveScopes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns the Google OAuth grant used for Drive uploads.
 *
 * Uses the Play Services Authorization API rather than GoogleSignIn: GoogleSignIn - and with it
 * GoogleAccountCredential, which needed an Account - was removed in play-services-auth 22. The
 * Authorization API hands back a bare OAuth access token instead, so token lifetime is managed
 * here: cached briefly, re-fetched silently on expiry, force-refreshed when Drive answers 401.
 *
 * Only the narrow drive.file scope is requested, which limits the app to files it created.
 *
 * The grant is **pinned to one account**. Nothing in the Authorization API guarantees that a
 * silent re-authorization resolves the same Google account it did last time - a device with
 * several signed-in accounts can hand back a different one - and uploading a user's recordings
 * into a stranger's Drive is not a recoverable mistake. So the account is pinned two ways:
 * every request carries [AuthorizationRequest.Builder.setAccount], which prevents the drift,
 * and every adopted token is checked against the recorded account id, which detects it if the
 * pin is ever not honoured.
 */
@Singleton
class DriveAuthManager @Inject constructor(
    private val appPreferences: AppPreferences,
    private val identityResolver: DriveAccountIdentityResolver,
    private val authorizationClient: DriveAuthorizationClient,
    private val driveServiceFactory: DriveServiceFactory,
    @ApplicationScope private val applicationScope: CoroutineScope
) {
    companion object {
        private const val TAG = "DriveAuthManager"

        /** Account type every Google account on the device carries. */
        private const val GOOGLE_ACCOUNT_TYPE = "com.google"

        /**
         * Access tokens last an hour. Re-authorizing is a cheap silent call once consent is
         * granted, so expire early rather than risk racing the real expiry mid-upload.
         */
        private const val TOKEN_TTL_MS = 45 * 60 * 1000L

        /**
         * How long [accountMatchesPin] waits for the identity lookup before giving up on it.
         *
         * The lookup is one small metadata call, so this is generous on any working network. It
         * exists for the networks where the call neither succeeds nor fails: google-http-client's
         * 20s default applies per resolved address rather than per request, so a blackholed
         * connect to googleapis.com took 320s to throw on the device in #102.
         */
        private const val IDENTITY_LOOKUP_TIMEOUT_MS = 10_000L

        /**
         * How long any single Play Services authorization call may take. Generous: it is a
         * local IPC that normally answers in well under a second, and a bound that fires on a
         * merely slow device would report a working grant as failed. The revocation is the
         * exception: it goes to the network, and is bounded because the next connect waits for it.
         */
        private const val PLAY_SERVICES_TIMEOUT_MS = 30_000L

        /**
         * How long an outstanding identity lookup stays reusable by a later adoption.
         *
         * A judgement rather than a measurement, and it is a trade between two failures. Too
         * short and `sharedLookupFor` dedupes nothing - callers are serialized behind
         * [sessionMutex] and so arrive a whole [IDENTITY_LOOKUP_TIMEOUT_MS] apart, which is why
         * a window at the budget would never reuse anything. Too long and a network that
         * recovers mid-stall keeps rejoining the dead socket for the ~320s an orphan can live,
         * resolving "unknown" and pinning nothing the whole time. A minute collapses a storm of
         * taps into a handful of lookups while keeping that blind window short.
         */
        private const val LOOKUP_REUSE_WINDOW_MS = 60_000L
    }

    private class OutstandingLookup(
        val startedAt: Long,
        val deferred: Deferred<DriveAccountIdentity?>
    )

    /** Outcome of asking for authorization without showing UI ourselves. */
    sealed class AuthorizationOutcome {
        /** Consent already granted; Drive is usable now. */
        data object Authorized : AuthorizationOutcome()

        /** The user must approve; launch [pendingIntent] and report back the result. */
        data class ConsentRequired(val pendingIntent: PendingIntent) : AuthorizationOutcome()

        /**
         * The grant resolved to a different Google account than the one the uploads belong to.
         * Distinct from [Failed] because it is not retryable and the user has to be told: the
         * fix is to disconnect and reconnect deliberately, choosing an account.
         */
        data object AccountMismatch : AuthorizationOutcome()

        data object Failed : AuthorizationOutcome()
    }

    private val driveScope = Scope(DriveScopes.DRIVE_FILE)

    /**
     * Address of the pinned account, mirrored from [AppPreferences] so the hot paths - token
     * refresh above all - do not have to read DataStore. `null` means nothing is pinned yet.
     */
    @Volatile
    private var pinnedEmail: String? = null

    @Volatile
    private var pinnedAccountId: String? = null

    @Volatile
    private var pinLoaded = false

    /** Not on disk yet: the next adoption whose identity lookup answers writes the pin again. */
    private var pinUnsaved = false

    private val _isAuthorized = MutableStateFlow(false)

    /** Whether Drive uploads are currently authorized. */
    val isAuthorized: StateFlow<Boolean> = _isAuthorized.asStateFlow()

    /**
     * Guards the whole authorize/adopt/clear sequence, so a transient failure in one caller
     * cannot wipe the session another caller just established.
     *
     * Lock order is [sessionMutex] then [tokenMutex], never the reverse. [validToken] is the one
     * path that takes [tokenMutex] alone: it runs inside the Drive client's request initializer,
     * which cannot wait on a session operation without deadlocking the request it is serving.
     */
    private val sessionMutex = Mutex()

    /** Guarded by [sessionMutex]; see `sharedLookupFor`. */
    private val lookupsInFlight = mutableMapOf<String, OutstandingLookup>()

    /** The last sign-out's revocation, which may still be running. Guarded by [sessionMutex]. */
    private var revocation: Job? = null

    private val tokenMutex = Mutex()
    /** Read without [tokenMutex] by the late pin only - see `pinWhateverTheOrphanResolves`. */
    @Volatile
    private var cachedToken: String? = null
    private var cachedTokenAt = 0L

    @Volatile
    private var driveService: Drive? = null

    private val generation = AtomicInteger(0)

    /**
     * Changes whenever the grant does. Anything caching account-scoped Drive state - folder ids
     * above all - must compare this before reusing it, instead of relying on callers to remember
     * to invalidate. A reconnect may be to a different account, whose Drive cannot see the ids.
     */
    val grantGeneration: Int get() = generation.get()

    /** The authorized Drive client, or null while unauthorized. */
    val drive: Drive? get() = driveService

    /**
     * Asks for the Drive grant. Returns [AuthorizationOutcome.Authorized] when consent already
     * exists (no UI shown), otherwise a pending intent the caller must launch.
     */
    suspend fun authorize(): AuthorizationOutcome = sessionMutex.withLock {
        // Asked while the old grant is still being withdrawn, Play Services would hand it back.
        revocation?.join()
        val result = try {
            loadPin()
            withTimeout(PLAY_SERVICES_TIMEOUT_MS) {
                authorizationClient.authorize(authorizationRequest())
            }
        } catch (e: TimeoutCancellationException) {
            // Bounded for the same reason as the identity lookup below, and ordered before the
            // CancellationException arm because a timeout is one. Unlike the lookup this call is
            // a genuinely cancellable Task, so the bound aborts it rather than abandoning it.
            Log.w(TAG, "Play Services did not answer the authorization request in time")
            return@withLock AuthorizationOutcome.Failed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed request is not evidence the grant is gone - it is usually the network.
            // Tearing the session down here would kill an upload session that still works.
            Log.e(TAG, "Drive authorization request failed", e)
            return@withLock AuthorizationOutcome.Failed
        }

        val pendingIntent = result.pendingIntent
        if (result.hasResolution() && pendingIntent != null) {
            // Needing consent means the grant is gone until the user approves again. Drop the
            // session rather than leave it reported as live - otherwise the UI keeps offering
            // Disconnect for an account that can no longer upload anything.
            clearLocked()
            return@withLock AuthorizationOutcome.ConsentRequired(pendingIntent)
        }

        adoptLocked(result)
    }

    /**
     * Restores authorization on app start without ever showing UI. Returns false when the user
     * has not granted access yet, or revoked it since.
     */
    suspend fun restoreSession(): Boolean = authorize() is AuthorizationOutcome.Authorized

    /**
     * Completes the flow with the data returned by the launched consent intent.
     * Never returns [AuthorizationOutcome.ConsentRequired] - consent has already been shown.
     */
    suspend fun handleAuthorizationResult(data: Intent?): AuthorizationOutcome =
        sessionMutex.withLock {
            if (data == null) {
                clearLocked()
                return@withLock AuthorizationOutcome.Failed
            }
            try {
                adoptLocked(authorizationClient.resultFromIntent(data))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Drive consent result could not be read", e)
                clearLocked()
                AuthorizationOutcome.Failed
            }
        }

    /**
     * Drops the session, forgets the pinned account and revokes the grant at Google, so the next
     * connect is free to choose a different account. All three are needed: a kept pin refuses any
     * other account, and a kept grant is handed back silently, with no account chooser.
     *
     * Only for a disconnect the user asked for. A lapsed subscription keeps its grant (#85).
     *
     * Returns without waiting for Google: the revocation is a network call, and a caller scoped
     * to a screen must neither stall on it nor cancel it by leaving. The rest is not cancellable
     * either, the wait for the lock included: a slow restore can hold it for tens of seconds.
     *
     * @throws IOException when the forgotten pin could not be saved. This process is signed out
     * all the same; the stored pin is the old account's until a later connect saves its own.
     */
    suspend fun signOut() = withContext(NonCancellable) {
        sessionMutex.withLock {
            val email = pinnedEmail?.takeIf { it.isNotEmpty() }
            val hasGrantToRevoke = driveService != null || email != null
            clearLocked()
            if (hasGrantToRevoke) {
                revocation = applicationScope.launch { revokeGrant(email) }
            }
            pinnedAccountId = null
            pinnedEmail = null
            pinLoaded = true
            pinUnsaved = false
            appPreferences.setDriveAccount(null, null)
        }
    }

    /** Best effort: offline, the grant survives and the next connect reuses it silently. */
    private suspend fun revokeGrant(email: String?) {
        try {
            val request = RevokeAccessRequest.builder()
                .setScopes(listOf(driveScope))
                .apply { email?.let { setAccount(Account(it, GOOGLE_ACCOUNT_TYPE)) } }
                .build()
            withTimeout(PLAY_SERVICES_TIMEOUT_MS) { authorizationClient.revokeAccess(request) }
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "Play Services did not answer the Drive revocation in time")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Could not revoke the Drive grant", e)
        }
    }

    /** Caller must hold [sessionMutex]. */
    private suspend fun adoptLocked(result: AuthorizationResult): AuthorizationOutcome {
        val token = result.accessToken
        if (token.isNullOrEmpty()) {
            Log.w(TAG, "Authorization returned no access token")
            clearLocked()
            return AuthorizationOutcome.Failed
        }
        if (!grantsDriveScope(result)) {
            Log.w(TAG, "Drive scope was not granted")
            clearLocked()
            return AuthorizationOutcome.Failed
        }

        // Checked before the token is published to the rest of the app: the sync loop watches
        // isAuthorized, so adopting first and verifying after would leave a window in which
        // segments could upload to the wrong Drive.
        if (!accountMatchesPin(token)) {
            clearLocked()
            return AuthorizationOutcome.AccountMismatch
        }

        tokenMutex.withLock {
            cachedToken = token
            cachedTokenAt = SystemClock.elapsedRealtime()
        }

        if (driveService == null) {
            driveService = buildDriveService()
        }
        generation.incrementAndGet()
        _isAuthorized.value = true
        return AuthorizationOutcome.Authorized
    }

    /** Caller must hold [sessionMutex]. */
    private suspend fun clearLocked() {
        tokenMutex.withLock { resetTokenLocked() }
        invalidateSession()
    }

    /** Caller must hold [tokenMutex]. */
    private fun resetTokenLocked() {
        cachedToken = null
        cachedTokenAt = 0L
    }

    private fun invalidateSession() {
        driveService = null
        _isAuthorized.value = false
        generation.incrementAndGet()
    }

    private fun grantsDriveScope(result: AuthorizationResult): Boolean =
        result.grantedScopes.any { it == driveScope.scopeUri }

    /**
     * Loads the pinned account once per process. Reading it lazily rather than in the
     * constructor keeps this class free of init-time IO and of a coroutine scope of its own.
     */
    private suspend fun loadPin() {
        if (pinLoaded) return
        pinnedAccountId = appPreferences.driveAccountId.first()
        pinnedEmail = appPreferences.driveAccountEmail.first()
        pinLoaded = true
    }

    /**
     * The authorization request, pinned to the recorded account when there is one.
     *
     * Pinning is what actually prevents account drift; the identity check in [adoptLocked] only
     * detects drift that slipped through. Both exist because the consequence - recordings
     * uploaded to somebody else's Drive - cannot be undone.
     */
    private fun authorizationRequest(): AuthorizationRequest =
        AuthorizationRequest.builder()
            .setRequestedScopes(listOf(driveScope))
            .apply {
                pinnedEmail?.takeIf { it.isNotEmpty() }?.let { email ->
                    setAccount(Account(email, GOOGLE_ACCOUNT_TYPE))
                }
            }
            .build()

    /**
     * Checks the token's account against the pin, recording it when nothing is pinned yet.
     *
     * A lookup that fails is "unknown", never "different": the network is the usual reason, and
     * refusing a working grant over a failed lookup would kill sync for the wrong reason. Drift
     * is still prevented by the pin on the request itself - this is the backstop, not the guard.
     */
    private suspend fun accountMatchesPin(token: String): Boolean {
        loadPin()
        val identity = resolveIdentityWithinBudget(token)
        val pinned = pinnedAccountId

        if (identity == null) {
            if (pinned == null) {
                Log.w(TAG, "Adopting a grant whose account could not be resolved; not pinning")
            }
            return true
        }

        if (pinned != null && pinned != identity.accountId) {
            Log.w(TAG, "Drive grant resolved to a different account than the pinned one")
            return false
        }

        if (pinned == null || pinnedEmail != identity.email || pinUnsaved) {
            // The first connect, a pin still to be saved, or the same account under a changed
            // address: pinning on the id and refreshing the address keeps a renamed one working.
            pin(identity)
        }
        return true
    }

    /**
     * Pins [identity] for this process even when it cannot be saved (#270): a full disk is no
     * reason to refuse a working grant, and an unpinned session could drift to another account.
     *
     * Caller must hold [sessionMutex].
     */
    private suspend fun pin(identity: DriveAccountIdentity) {
        pinnedAccountId = identity.accountId
        pinnedEmail = identity.email
        pinUnsaved = true
        try {
            appPreferences.setDriveAccount(identity.accountId, identity.email)
            pinUnsaved = false
        } catch (e: IOException) {
            Log.w(TAG, "Could not save the Drive account pin", e)
        }
    }

    /**
     * The identity lookup, bounded - and **abandoned rather than cancelled** when the bound is
     * reached.
     *
     * The distinction is the whole point: [DriveAboutIdentityResolver] ends in a blocking
     * `execute()` on a socket that no cancellation can cut short, so a `withTimeout` around the
     * call itself would not return until the call did. Only this coroutine's *wait* is cut short,
     * because it waits while holding [sessionMutex] - see the #102 bullet in CLAUDE.md.
     */
    private suspend fun resolveIdentityWithinBudget(token: String): DriveAccountIdentity? {
        val lookup = sharedLookupFor(token)
        return try {
            val identity = withTimeout(IDENTITY_LOOKUP_TIMEOUT_MS) { lookup.await() }
            dropAnsweredLookup(token, lookup)
            identity
        } catch (e: TimeoutCancellationException) {
            // Caught by its own type, not as CancellationException: a caller cancelled from
            // outside must still unwind rather than be reported as a slow lookup.
            Log.w(TAG, "Drive identity lookup did not answer within ${IDENTITY_LOOKUP_TIMEOUT_MS}ms")
            pinWhateverTheOrphanResolves(token, lookup)
            null
        }
    }

    /**
     * The outstanding lookup for [token], starting one only when there is none.
     *
     * An abandoned lookup is still running, and on a network that tarpits connects to
     * googleapis.com it holds a [kotlinx.coroutines.Dispatchers.IO] thread, a throwaway Drive
     * client and a pending socket for the ~320s measured in #102. The callers that reach
     * [accountMatchesPin] repeat freely - a Settings entry, an app launch, a Connect tap - so
     * without this they stack orphans in the pool Room, DataStore and the uploads share.
     *
     * Deduping by token rather than skipping the lookup once [pinnedAccountId] is set is
     * deliberate: the lookup is the *detection* half of the account pin, so skipping it would
     * remove the backstop this class documents.
     *
     * Only *outstanding* lookups are shared, never answers: a completed one is dropped rather
     * than cached, so no verdict reached under one grant can be read back under another.
     *
     * What is shared is a lookup that has usually been **abandoned** already — its first caller
     * gave up at [IDENTITY_LOOKUP_TIMEOUT_MS] while it kept running — so reuse is bounded by
     * [LOOKUP_REUSE_WINDOW_MS] rather than by the lookup's own life. Past that an adoption asks
     * again on a fresh socket, which is what lets a network that recovered mid-stall pin at all;
     * the orphan is left running, never cancelled, and its watcher still records a late pin.
     *
     * The saving is largest when Play Services keeps handing back one access token for a live
     * grant, which is the shape this is written against; lookups for *distinct* tokens still
     * stack one orphan each, which is [#117](https://github.com/jacoelt/backrecorder/issues/117).
     *
     * Caller must hold [sessionMutex]: every path here runs under [adoptLocked], and the map
     * needs no lock of its own.
     */
    private fun sharedLookupFor(token: String): Deferred<DriveAccountIdentity?> {
        val now = SystemClock.elapsedRealtime()
        lookupsInFlight.values.removeAll {
            it.deferred.isCompleted || now - it.startedAt >= LOOKUP_REUSE_WINDOW_MS
        }
        return lookupsInFlight.getOrPut(token) {
            OutstandingLookup(now, applicationScope.async { identityResolver.resolve(token) })
        }.deferred
    }

    /**
     * Forgets a lookup that has answered, from whichever side received the answer.
     *
     * An answered lookup is nobody's to keep: it holds an account's address and id - a
     * stranger's where the pin refused the grant - under its access token. `sharedLookupFor`
     * drops it too, but only when some later adoption happens by, which on the network this is
     * written for is long after the user gave up and left, and may be never.
     *
     * Identity rather than equality: a replacement for the same token is a different `async`,
     * and an earlier answer must not drop it.
     *
     * Caller must hold [sessionMutex].
     */
    private fun dropAnsweredLookup(token: String, lookup: Deferred<DriveAccountIdentity?>) {
        if (lookupsInFlight[token]?.deferred === lookup) lookupsInFlight.remove(token)
    }

    /**
     * Records the pin from an abandoned lookup if it ever answers.
     *
     * Without this the bound would have *weakened* the account pin rather than left it alone. A
     * lookup that does not answer leaves `pinnedAccountId` null, and an unpinned session omits
     * [AuthorizationRequest.Builder.setAccount] from every later request - which is the drift
     * guard itself, not a nicety. Before the bound existed a slow network still pinned, because
     * the caller waited however long it took; after it, a first connect over a tarpitted network
     * would adopt a grant and pin nothing.
     *
     * Only ever *adds* a pin that is missing, under the lock, and only while the token it asked
     * about is still the live one — so a sign-out, a re-grant, or a pin recorded in the meantime
     * all leave it with nothing to say. The token is the right identity to compare, not the
     * grant generation: the adoption this lookup belongs to bumps that generation itself. An
     * access token belongs to exactly one grant for one account, so an unchanged token means an
     * unchanged account; every teardown path nulls it under [tokenMutex].
     *
     * The token is read [Volatile] rather than under [tokenMutex], because taking that lock from
     * inside [sessionMutex] would park a Connect or Disconnect tap behind a token refresh for as
     * long as `PLAY_SERVICES_TIMEOUT_MS` — a narrower version of the very stall #102 is about.
     * Losing the race against a concurrent refresh costs a pin that the next connect records.
     */
    private fun pinWhateverTheOrphanResolves(
        token: String,
        lookup: Deferred<DriveAccountIdentity?>
    ) {
        applicationScope.launch {
            // Guarded because this scope has a SupervisorJob and no exception handler: an
            // uncaught throw here takes the whole process down, from work the user never started.
            try {
                val identity = lookup.await()
                sessionMutex.withLock {
                    dropAnsweredLookup(token, lookup)

                    if (identity == null || pinnedAccountId != null || cachedToken != token) {
                        return@withLock
                    }
                    pin(identity)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Could not record the Drive account pin", e)
            }
        }
    }

    /**
     * Returns a usable access token, silently re-authorizing when the cached one is stale.
     * Null means the grant is gone and the user has to reconnect.
     *
     * Every failure path drops the session. Leaving the cache populated would mean replaying a
     * token Drive has already rejected for the rest of the 45-minute TTL, while the UI still
     * reported the account as connected.
     *
     * `internal` only so the Play Services bound below is testable; no caller outside this class.
     */
    internal suspend fun validToken(forceRefresh: Boolean): String? = tokenMutex.withLock {
        // Refuse to mint a token for a session that has been signed out. Without this a request
        // already in flight when the user disconnects would quietly re-authorize and complete.
        if (driveService == null) return@withLock null
        val entryGeneration = generation.get()

        val now = SystemClock.elapsedRealtime()
        val cached = cachedToken
        if (!forceRefresh && cached != null && now - cachedTokenAt < TOKEN_TTL_MS) {
            return@withLock cached
        }

        val result = try {
            // Pinned like every other request, so a refresh cannot silently slide onto another
            // account. The identity is not re-checked here: that needs a Drive call, and this
            // runs inside the Drive request initializer.
            //
            // Bounded like the one in authorize(), and this site matters more: it runs under
            // runBlocking inside the Drive request initializer, so a Play Services call that
            // never answers blocks the calling thread - and with it SavedRecordingUploader,
            // which holds its single upload mutex across the transfer.
            withTimeout(PLAY_SERVICES_TIMEOUT_MS) {
                authorizationClient.authorize(authorizationRequest())
            }
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "Play Services did not answer the token refresh in time")
            return@withLock null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed request is not evidence the grant is gone; it is usually the network.
            // Dropping the session here would null the Drive client from inside a live request
            // and leave sync dead for the rest of the process over one blip.
            Log.e(TAG, "Silent token refresh failed", e)
            return@withLock null
        }

        // The session may have been signed out while the request was in flight.
        if (driveService == null || generation.get() != entryGeneration) return@withLock null

        // These three DO mean the grant is gone, so the session goes with them.
        if (result.hasResolution()) return@withLock dropSessionLocked()

        // A refresh is a fresh grant decision, so re-check the scope exactly as adoptLocked
        // does: a grant narrowed since the last check would otherwise go unnoticed.
        if (!grantsDriveScope(result)) {
            Log.w(TAG, "Drive scope is no longer granted")
            return@withLock dropSessionLocked()
        }

        val token = result.accessToken?.takeIf { it.isNotEmpty() }
            ?: return@withLock dropSessionLocked()

        cachedToken = token
        cachedTokenAt = now
        token
    }

    /** Clears the session and returns null. Caller must hold [tokenMutex]. */
    private fun dropSessionLocked(): String? {
        resetTokenLocked()
        invalidateSession()
        return null
    }

    private fun buildDriveService(): Drive {
        val initializer = HttpRequestInitializer { request ->
            // The token bridge below blocks the calling thread, so a Drive call from the main
            // thread would ANR. Every call site goes through Dispatchers.IO; nothing enforced
            // that, so fail loudly if a new one ever does not.
            check(Looper.myLooper() != Looper.getMainLooper()) {
                "Drive requests must not run on the main thread"
            }

            val token = runBlocking { validToken(forceRefresh = false) }
                ?: throw IOException("No Drive access token available")
            request.headers.setAuthorization("Bearer $token")

            request.setUnsuccessfulResponseHandler { httpRequest, response, supportsRetry ->
                val refreshed = if (response.statusCode == 401 && supportsRetry) {
                    runBlocking { validToken(forceRefresh = true) }
                } else {
                    null
                }

                if (refreshed != null) {
                    httpRequest.headers.setAuthorization("Bearer $refreshed")
                }
                refreshed != null
            }
        }

        return driveServiceFactory.create(initializer)
    }
}
