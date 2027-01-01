package com.backrecorderapp.data.cloud

import android.app.PendingIntent
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import com.backrecorderapp.data.preferences.AppPreferences
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.api.services.drive.Drive
import com.google.api.services.drive.DriveScopes
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Covers the grant state machine.
 *
 * Every failure mode here is silent by nature: the app reports "Connected" for a grant that is
 * gone, or throws away a working session because the network blinked. Both were real regressions
 * on this branch, so each is pinned by a test rather than a comment.
 */
class DriveAuthManagerTest {

    private lateinit var client: DriveAuthorizationClient
    private lateinit var driveServiceFactory: DriveServiceFactory
    private lateinit var preferences: AppPreferences

    @Before
    fun setup() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0

        // elapsedRealtime backs the token TTL and is a real Android static.
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1_000L

        // Scope(...) validates its argument through GMS Preconditions, which calls TextUtils.
        mockkStatic(TextUtils::class)
        every { TextUtils.isEmpty(any()) } returns false

        client = mockk(relaxed = true)
        preferences = mockk(relaxed = true)
        // The Drive client itself is never called here: these tests cover the grant state
        // machine, and DriveSyncE2eTest covers the real client against a fake backend.
        driveServiceFactory = mockk(relaxed = true)
        every { driveServiceFactory.create(any()) } returns mockk<Drive>(relaxed = true)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    /** An authorization the API considers complete, with whatever scopes were granted. */
    private fun grant(
        token: String? = "token-1",
        scopes: List<String> = listOf(DriveScopes.DRIVE_FILE)
    ): AuthorizationResult = mockk(relaxed = true) {
        every { hasResolution() } returns false
        every { pendingIntent } returns null
        every { accessToken } returns token
        every { grantedScopes } returns scopes
    }

    /** An authorization that needs the user to approve it — i.e. the grant is not in place. */
    private fun consentNeeded(): AuthorizationResult = mockk(relaxed = true) {
        every { hasResolution() } returns true
        every { pendingIntent } returns mockk<PendingIntent>(relaxed = true)
    }

    private fun answersWith(result: AuthorizationResult) {
        coEvery { client.authorize(any()) } returns result
    }

    private fun answersWith(error: Throwable) {
        coEvery { client.authorize(any()) } throws (error as? Exception ?: IOException(error))
    }

    /** A resolver that always reports [identity] - null meaning "could not be determined". */
    private fun resolverFor(identity: DriveAccountIdentity?) =
        object : DriveAccountIdentityResolver {
            override suspend fun resolve(accessToken: String): DriveAccountIdentity? = identity
        }

    /**
     * By default nothing is pinned and the account cannot be resolved, which is the shape the
     * pre-pinning tests were written against.
     *
     * An extension on [TestScope] so the manager's application scope shares this test's
     * scheduler: the identity lookup runs on that scope and is awaited under a timeout, so a
     * scope on any other scheduler would make every lookup here look like it timed out.
     */
    private fun TestScope.newManager(
        resolver: DriveAccountIdentityResolver = resolverFor(null),
        pinnedAccountId: String? = null,
        pinnedEmail: String? = null
    ): DriveAuthManager {
        every { preferences.driveAccountId } returns flowOf(pinnedAccountId)
        every { preferences.driveAccountEmail } returns flowOf(pinnedEmail)
        return DriveAuthManager(
            preferences,
            resolver,
            client,
            driveServiceFactory,
            CoroutineScope(StandardTestDispatcher(testScheduler))
        )
    }

    @Test
    fun `a complete grant authorizes and exposes a Drive client`() = runTest {
        answersWith(grant())
        val auth = newManager()

        val outcome = auth.authorize()

        assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, outcome)
        assertTrue(auth.isAuthorized.value)
        assertNotNull(auth.drive)
    }

    @Test
    fun `a grant without the drive scope is refused`() = runTest {
        // Accepting it would report Drive as connected while every upload 403s.
        answersWith(grant(scopes = listOf("https://www.googleapis.com/auth/userinfo.email")))
        val auth = newManager()

        val outcome = auth.authorize()

        assertEquals(DriveAuthManager.AuthorizationOutcome.Failed, outcome)
        assertFalse(auth.isAuthorized.value)
        assertNull(auth.drive)
    }

    @Test
    fun `a grant with no access token is refused`() = runTest {
        answersWith(grant(token = null))
        val auth = newManager()

        assertEquals(DriveAuthManager.AuthorizationOutcome.Failed, auth.authorize())
        assertFalse(auth.isAuthorized.value)
    }

    @Test
    fun `needing consent clears the session instead of reporting it as live`() = runTest {
        answersWith(grant())
        val auth = newManager()
        auth.authorize()
        assertTrue(auth.isAuthorized.value)

        // The user revoked access at Google; the next silent check needs consent again.
        answersWith(consentNeeded())
        val outcome = auth.authorize()

        assertTrue(outcome is DriveAuthManager.AuthorizationOutcome.ConsentRequired)
        // Without this the Settings row keeps offering Disconnect for a dead account and never
        // offers Connect.
        assertFalse(auth.isAuthorized.value)
        assertNull(auth.drive)
    }

    /** Not "nothing pinned" (#213): asking without the pin could adopt a different account. */
    @Test
    fun `an unreadable pinned account fails without asking for the grant`() = runTest {
        val auth = newManager()
        every { preferences.driveAccountId } returns flow { throw IOException("corrupt") }

        assertEquals(DriveAuthManager.AuthorizationOutcome.Failed, auth.authorize())
        coVerify(exactly = 0) { client.authorize(any()) }
    }

    @Test
    fun `a transient failure does not tear down a working session`() = runTest {
        answersWith(grant())
        val auth = newManager()
        auth.authorize()
        val driveBefore = auth.drive

        // A network blip, not evidence the grant is gone. Dropping the session here left sync
        // dead for the rest of the process.
        answersWith(IOException("network"))
        val outcome = auth.authorize()

        assertEquals(DriveAuthManager.AuthorizationOutcome.Failed, outcome)
        assertTrue("the existing session must survive", auth.isAuthorized.value)
        assertEquals(driveBefore, auth.drive)
    }

    @Test
    fun `signOut drops the session`() = runTest {
        answersWith(grant())
        val auth = newManager()
        auth.authorize()

        auth.signOut()

        assertFalse(auth.isAuthorized.value)
        assertNull(auth.drive)
    }

    @Test
    fun `restoreSession reports whether the grant is usable`() = runTest {
        answersWith(grant())
        val auth = newManager()
        assertTrue(auth.restoreSession())

        answersWith(consentNeeded())
        assertFalse(auth.restoreSession())
    }

    @Test
    fun `a null consent result is treated as a failure and clears the session`() = runTest {
        answersWith(grant())
        val auth = newManager()
        auth.authorize()

        assertEquals(
            DriveAuthManager.AuthorizationOutcome.Failed,
            auth.handleAuthorizationResult(null)
        )
        assertFalse(auth.isAuthorized.value)
    }

    @Test
    fun `the grant generation changes whenever the grant does`() = runTest {
        // DriveCloudStorage keys its folder-id cache to this. If it did not move on a reconnect,
        // a different account's Drive would be addressed with the previous account's folder ids.
        answersWith(grant())
        val auth = newManager()
        val atStart = auth.grantGeneration

        auth.authorize()
        val afterConnect = auth.grantGeneration
        assertTrue("connecting must change the generation", afterConnect != atStart)

        auth.signOut()
        assertTrue("disconnecting must change it too", auth.grantGeneration != afterConnect)
    }

    @Test
    fun `a re-grant after sign-out changes the generation again`() = runTest {
        answersWith(grant())
        val auth = newManager()
        auth.authorize()
        auth.signOut()
        val afterSignOut = auth.grantGeneration

        answersWith(grant(token = "token-2"))
        auth.authorize()

        assertTrue(auth.grantGeneration != afterSignOut)
        assertTrue(auth.isAuthorized.value)
    }

    // --- Account pinning -------------------------------------------------------------------
    //
    // A silent re-authorization can resolve a different Google account on a device with several
    // signed in. Uploading a user's recordings into somebody else's Drive is not recoverable, so
    // the grant is pinned to one account and every adopted token is checked against it.

    @Test
    fun `a pinned account is set on the authorization request`() = runTest {
        // This is the mechanism that actually prevents drift; the identity check afterwards only
        // detects drift that got through. Without setAccount, Play Services is free to resolve
        // whichever account it considers current.
        val request = slot<AuthorizationRequest>()
        coEvery { client.authorize(capture(request)) } returns grant()

        val auth = newManager(
            resolver = resolverFor(DriveAccountIdentity("acct-1", "a@x.com")),
            pinnedAccountId = "acct-1",
            pinnedEmail = "a@x.com"
        )
        auth.authorize()

        // Only the presence of the account is asserted, not its address: android.accounts.Account
        // is a stub in the unit-test android.jar, so its fields read back null however it was
        // constructed. Presence is the part that distinguishes pinned from unpinned.
        assertNotNull(
            "the request must carry the pinned account",
            request.captured.account
        )
    }

    @Test
    fun `no account is pinned before one is known`() = runTest {
        // On the very first connect there is nothing to pin, and pinning a placeholder would
        // stop the account picker from ever appearing.
        val request = slot<AuthorizationRequest>()
        coEvery { client.authorize(capture(request)) } returns grant()

        newManager().authorize()

        assertNull(request.captured.account)
    }

    @Test
    fun `the first connect records the account the grant belongs to`() = runTest {
        answersWith(grant())
        val auth = newManager(resolver = resolverFor(DriveAccountIdentity("acct-1", "a@x.com")))

        assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, auth.authorize())
        // Without a recorded id there is nothing for a later grant to be checked against.
        coVerify { preferences.setDriveAccount("acct-1", "a@x.com") }
    }

    @Test
    fun `a grant resolving to a different account is refused and drops the session`() = runTest {
        answersWith(grant())
        val auth = newManager(
            resolver = resolverFor(DriveAccountIdentity("acct-2", "intruder@x.com")),
            pinnedAccountId = "acct-1",
            pinnedEmail = "a@x.com"
        )

        val outcome = auth.authorize()

        assertEquals(DriveAuthManager.AuthorizationOutcome.AccountMismatch, outcome)
        // The session must never be published: the sync loop watches isAuthorized, and one tick
        // is all it takes to upload a segment to the wrong Drive.
        assertFalse(auth.isAuthorized.value)
        assertNull(auth.drive)
        coVerify(exactly = 0) { preferences.setDriveAccount("acct-2", any()) }
    }

    @Test
    fun `a grant resolving to the pinned account is accepted`() = runTest {
        answersWith(grant())
        val auth = newManager(
            resolver = resolverFor(DriveAccountIdentity("acct-1", "a@x.com")),
            pinnedAccountId = "acct-1",
            pinnedEmail = "a@x.com"
        )

        assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, auth.authorize())
        assertTrue(auth.isAuthorized.value)
    }

    @Test
    fun `the same account under a new address stays connected`() = runTest {
        // Pinning is on the Drive permissionId precisely so a renamed account keeps working.
        answersWith(grant())
        val auth = newManager(
            resolver = resolverFor(DriveAccountIdentity("acct-1", "renamed@x.com")),
            pinnedAccountId = "acct-1",
            pinnedEmail = "a@x.com"
        )

        assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, auth.authorize())
        coVerify { preferences.setDriveAccount("acct-1", "renamed@x.com") }
    }

    @Test
    fun `an unresolvable account does not tear down a pinned session`() = runTest {
        // The lookup is a network call. Treating its failure as "different account" would kill
        // sync every time the connection blinked - the same mistake as dropping the session on a
        // failed refresh. Drift is prevented by the pin on the request itself.
        answersWith(grant())
        val auth = newManager(
            resolver = resolverFor(null),
            pinnedAccountId = "acct-1",
            pinnedEmail = "a@x.com"
        )

        assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, auth.authorize())
        assertTrue(auth.isAuthorized.value)
    }

    @Test
    fun `signing out forgets the pin so another account can be chosen`() = runTest {
        answersWith(grant())
        val auth = newManager(
            resolver = resolverFor(DriveAccountIdentity("acct-1", "a@x.com")),
            pinnedAccountId = "acct-1",
            pinnedEmail = "a@x.com"
        )
        auth.authorize()

        auth.signOut()

        // Keeping the pin would make every future connect an AccountMismatch, permanently
        // locking the user out of switching accounts.
        coVerify { preferences.setDriveAccount(null, null) }
    }

    // --- Pin writes on a full disk (#270) ------------------------------------------------------

    private fun pinWritesFail() {
        coEvery { preferences.setDriveAccount(any(), any()) } throws
            IOException("No space left on device")
    }

    @Test
    fun `a first connect whose pin cannot be saved still connects and pins this process`() =
        runTest {
            val request = slot<AuthorizationRequest>()
            coEvery { client.authorize(capture(request)) } returns grant()
            pinWritesFail()
            val auth = newManager(resolver = resolverFor(DriveAccountIdentity("acct-1", "a@x.com")))

            assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, auth.authorize())
            assertTrue(auth.isAuthorized.value)

            auth.authorize()
            assertNotNull("an unsaved pin must still guard requests", request.captured.account)
        }

    @Test
    fun `a pin that could not be saved is saved by the next adoption, then left alone`() = runTest {
        answersWith(grant())
        pinWritesFail()
        val auth = newManager(resolver = resolverFor(DriveAccountIdentity("acct-1", "a@x.com")))
        auth.authorize()

        coEvery { preferences.setDriveAccount(any(), any()) } returns Unit
        auth.authorize()
        auth.authorize()

        coVerify(exactly = 2) { preferences.setDriveAccount("acct-1", "a@x.com") }
    }

    @Test
    fun `a renamed account whose new address cannot be saved stays connected`() = runTest {
        answersWith(grant())
        pinWritesFail()
        val auth = newManager(
            resolver = resolverFor(DriveAccountIdentity("acct-1", "renamed@x.com")),
            pinnedAccountId = "acct-1",
            pinnedEmail = "a@x.com"
        )

        assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, auth.authorize())
    }

    @Test
    fun `an approved consent is kept when its pin cannot be saved`() = runTest {
        every { client.resultFromIntent(any()) } returns grant()
        pinWritesFail()
        val auth = newManager(resolver = resolverFor(DriveAccountIdentity("acct-1", "a@x.com")))

        assertEquals(
            DriveAuthManager.AuthorizationOutcome.Authorized,
            auth.handleAuthorizationResult(mockk(relaxed = true))
        )
        assertTrue(auth.isAuthorized.value)
    }

    @Test
    fun `a sign-out that cannot be saved still forgets the account, and reports it`() = runTest {
        val request = slot<AuthorizationRequest>()
        coEvery { client.authorize(capture(request)) } returns grant()
        var identity = DriveAccountIdentity("acct-1", "a@x.com")
        val resolver = object : DriveAccountIdentityResolver {
            override suspend fun resolve(accessToken: String) = identity
        }
        val auth = newManager(resolver, pinnedAccountId = "acct-1", pinnedEmail = "a@x.com")
        auth.authorize()
        pinWritesFail()

        assertTrue(runCatching { auth.signOut() }.exceptionOrNull() is IOException)
        assertFalse(auth.isAuthorized.value)
        assertNull(auth.drive)

        identity = DriveAccountIdentity("acct-2", "b@x.com")
        assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, auth.authorize())
        assertNull("the next connect must not ask for the old account", request.captured.account)
    }

    // --- Revoking the grant on an explicit disconnect ----------------------------------------
    //
    // Clearing only the local session left Google's grant in place, so the next connect was
    // answered silently with the same account and the chooser never appeared again.

    @Test
    fun `signing out revokes the pinned account's Drive grant`() = runTest {
        answersWith(grant())
        val request = slot<RevokeAccessRequest>()
        coEvery { client.revokeAccess(capture(request)) } returns Unit
        val auth = newManager(
            resolver = resolverFor(DriveAccountIdentity("acct-1", "a@x.com")),
            pinnedAccountId = "acct-1",
            pinnedEmail = "a@x.com"
        )
        auth.authorize()

        auth.signOut()
        advanceUntilIdle()

        coVerify(exactly = 1) { client.revokeAccess(any()) }
        assertNotNull("the request must name the account", request.captured.account)
        assertEquals(
            listOf(DriveScopes.DRIVE_FILE),
            request.captured.scopes.map { it.scopeUri }
        )
    }

    @Test
    fun `signing out revokes a grant whose account was never resolved`() = runTest {
        answersWith(grant())
        val request = slot<RevokeAccessRequest>()
        coEvery { client.revokeAccess(capture(request)) } returns Unit
        val auth = newManager()
        auth.authorize()

        auth.signOut()
        advanceUntilIdle()

        coVerify(exactly = 1) { client.revokeAccess(any()) }
        assertNull(request.captured.account)
    }

    @Test
    fun `signing out revokes a pinned grant whose session was already lost`() = runTest {
        answersWith(consentNeeded())
        val request = slot<RevokeAccessRequest>()
        coEvery { client.revokeAccess(capture(request)) } returns Unit
        val auth = newManager(pinnedAccountId = "acct-1", pinnedEmail = "a@x.com")
        auth.authorize()

        auth.signOut()
        advanceUntilIdle()

        coVerify(exactly = 1) { client.revokeAccess(any()) }
        assertNotNull(request.captured.account)
    }

    @Test
    fun `a sign-out whose caller goes away still completes`() = runTest {
        // Opening Settings restores the session, which can hold the lock for tens of seconds;
        // Disconnect then Back cancels the caller while it is still queued behind that.
        answersWith(grant())
        val auth = newManager()
        auth.authorize()
        val slowAnswer = CompletableDeferred<AuthorizationResult>()
        coEvery { client.authorize(any()) } coAnswers { slowAnswer.await() }
        launch { auth.authorize() }
        runCurrent()

        val disconnect = launch { auth.signOut() }
        runCurrent()
        disconnect.cancel()
        slowAnswer.complete(grant())
        advanceUntilIdle()

        assertFalse(auth.isAuthorized.value)
        coVerify { preferences.setDriveAccount(null, null) }
        coVerify(exactly = 1) { client.revokeAccess(any()) }
    }

    @Test
    fun `signing out does not wait for the revocation`() = runTest {
        answersWith(grant())
        coEvery { client.revokeAccess(any()) } coAnswers { awaitCancellation() }
        val auth = newManager()
        auth.authorize()
        val before = testScheduler.currentTime

        auth.signOut()

        assertEquals(before, testScheduler.currentTime)
        assertFalse(auth.isAuthorized.value)
        coVerify { preferences.setDriveAccount(null, null) }
    }

    @Test
    fun `a connect waits for the revocation still running`() = runTest {
        // Asked too early, Play Services would answer from the grant about to disappear: the
        // same account silently, on a token the revocation then kills.
        answersWith(grant())
        val auth = newManager()
        auth.authorize()
        var revoked = false
        coEvery { client.revokeAccess(any()) } coAnswers {
            delay(SLACK_MS)
            revoked = true
        }
        auth.signOut()

        coEvery { client.authorize(any()) } coAnswers {
            assertTrue("asked before the grant was revoked", revoked)
            consentNeeded()
        }

        assertTrue(auth.authorize() is DriveAuthManager.AuthorizationOutcome.ConsentRequired)
    }

    @Test
    fun `a revocation that never answers does not block the next connect for good`() = runTest {
        answersWith(grant())
        coEvery { client.revokeAccess(any()) } coAnswers { awaitCancellation() }
        val auth = newManager()
        auth.authorize()
        auth.signOut()

        val outcome = async { auth.authorize() }
        testScheduler.advanceTimeBy(PLAY_SERVICES_BUDGET_MS + SLACK_MS)
        runCurrent()

        assertTrue(outcome.isCompleted)
        assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, outcome.await())
    }

    @Test
    fun `a failed revocation still disconnects and leaves connecting possible`() = runTest {
        answersWith(grant())
        coEvery { client.revokeAccess(any()) } throws IOException("offline")
        val auth = newManager()
        auth.authorize()

        auth.signOut()
        advanceUntilIdle()

        assertFalse(auth.isAuthorized.value)
        assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, auth.authorize())
    }

    @Test
    fun `a second sign-out has nothing left to revoke`() = runTest {
        answersWith(grant())
        val auth = newManager()
        auth.authorize()

        auth.signOut()
        auth.signOut()
        advanceUntilIdle()

        coVerify(exactly = 1) { client.revokeAccess(any()) }
    }

    @Test
    fun `losing the session any other way never revokes the grant`() = runTest {
        answersWith(grant())
        val auth = newManager()
        auth.authorize()

        answersWith(consentNeeded())
        auth.authorize()
        auth.handleAuthorizationResult(null)
        advanceUntilIdle()

        coVerify(exactly = 0) { client.revokeAccess(any()) }
    }

    @Test
    fun `a connect after sign-out pins whichever account is chosen`() = runTest {
        // The pin is cleared on sign-out, so the next connect starts from nothing pinned and
        // adopts the new account rather than refusing it.
        answersWith(grant())
        val auth = newManager(resolver = resolverFor(DriveAccountIdentity("acct-2", "b@x.com")))

        assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, auth.authorize())
        coVerify { preferences.setDriveAccount("acct-2", "b@x.com") }
    }

    /**
     * A lookup that takes [durationMs] and **cannot be cancelled**, which is what the real one is:
     * `DriveAboutIdentityResolver` ends in a blocking `execute()` on a socket, so a `withTimeout`
     * wrapped around the call itself would not return until that call finished of its own accord.
     * A cancellable fake would let a fix that cannot work in production pass this test.
     */
    private fun uninterruptibleResolver(durationMs: Long) =
        object : DriveAccountIdentityResolver {
            override suspend fun resolve(accessToken: String): DriveAccountIdentity? =
                withContext(NonCancellable) {
                    delay(durationMs)
                    DriveAccountIdentity("acct-1", "a@x.com")
                }
        }

    @Test
    fun `a stalled identity lookup does not park the next authorize behind it`() = runTest {
        // #102: a lookup that never answers must not hold the session lock past the bound.
        answersWith(grant())
        val auth = newManager(resolver = uninterruptibleResolver(STALLED_LOOKUP_MS))

        val restore = launch { auth.restoreSession() }
        runCurrent()

        val tappedAt = testScheduler.currentTime
        val outcome = auth.authorize()
        val waited = testScheduler.currentTime - tappedAt

        assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, outcome)
        // Bounded against the timeout itself, not merely against the stall: a regression to ten
        // times the intended wait would still be under STALLED_LOOKUP_MS. Two budgets, because
        // this caller can queue behind the first one's.
        assertTrue(
            "the second caller waited ${waited}ms on the first caller's lookup",
            waited <= (2 * IDENTITY_LOOKUP_BUDGET_MS) + SLACK_MS
        )
        restore.join()
    }

    @Test
    fun `a lookup that answers after the bound still records the pin`() = runTest {
        // Discarding the abandoned lookup outright would weaken the pin rather than leave it
        // alone: an unpinned session omits setAccount from every later request, and before the
        // bound existed a slow network still pinned because the caller waited it out.
        answersWith(grant())
        val auth = newManager(resolver = uninterruptibleResolver(STALLED_LOOKUP_MS))

        assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, auth.authorize())
        // Nothing is known about the account at the moment of adoption, so nothing is claimed.
        coVerify(exactly = 0) { preferences.setDriveAccount(any(), any()) }

        advanceUntilIdle()

        coVerify(exactly = 1) { preferences.setDriveAccount("acct-1", "a@x.com") }
    }

    @Test
    fun `a lookup answering after sign-out pins nothing`() = runTest {
        // The guard that matters most: pinning an account the user has disconnected from - or
        // one belonging to a token that is no longer live - is the unrecoverable mistake this
        // class exists to prevent, and a late write is the one path that could still do it.
        //
        // This is the *token* guard specifically: signOut clears the pin too, so the refusal
        // cannot be coming from the already-pinned check.
        answersWith(grant())
        val auth = newManager(resolver = uninterruptibleResolver(STALLED_LOOKUP_MS))
        auth.authorize()

        auth.signOut()
        advanceUntilIdle()

        coVerify(exactly = 0) { preferences.setDriveAccount("acct-1", any()) }
    }

    @Test
    fun `a pin write that fails does not take the process down`() = runTest {
        // The late pin runs on the application scope, which has no exception handler: an
        // unreadable preferences file would otherwise kill the app from work nobody started.
        val request = slot<AuthorizationRequest>()
        coEvery { client.authorize(capture(request)) } returns grant()
        coEvery { preferences.setDriveAccount(any(), any()) } throws IOException("unwritable")
        var lookupMs = STALLED_LOOKUP_MS
        val auth = newManager(
            resolver = object : DriveAccountIdentityResolver {
                override suspend fun resolve(accessToken: String): DriveAccountIdentity {
                    withContext(NonCancellable) { delay(lookupMs) }
                    return DriveAccountIdentity("acct-1", "a@x.com")
                }
            }
        )

        assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, auth.authorize())
        advanceUntilIdle()

        assertTrue(auth.isAuthorized.value)

        lookupMs = 0
        coEvery { preferences.setDriveAccount(any(), any()) } returns Unit
        auth.authorize()

        assertNotNull("an unsaved late pin must still guard requests", request.captured.account)
        coVerify(exactly = 2) { preferences.setDriveAccount("acct-1", "a@x.com") }
    }

    @Test
    fun `a lookup answering after the account is already pinned does not rewrite it`() = runTest {
        answersWith(grant())
        val auth = newManager(
            resolver = uninterruptibleResolver(STALLED_LOOKUP_MS),
            pinnedAccountId = "acct-1",
            pinnedEmail = "a@x.com"
        )

        assertEquals(DriveAuthManager.AuthorizationOutcome.Authorized, auth.authorize())
        advanceUntilIdle()

        coVerify(exactly = 0) { preferences.setDriveAccount(any(), any()) }
    }

    /** Counts the calls it is asked to make, so sharing is measurable rather than inferred. */
    private class CountingResolver(
        private val durationMs: Long,
        private val identity: DriveAccountIdentity? = DriveAccountIdentity("acct-1", "a@x.com")
    ) : DriveAccountIdentityResolver {
        val tokensAsked = mutableListOf<String>()

        override suspend fun resolve(accessToken: String): DriveAccountIdentity? {
            tokensAsked += accessToken
            return withContext(NonCancellable) {
                delay(durationMs)
                identity
            }
        }
    }

    @Test
    fun `repeated authorizes share one outstanding lookup for the same token`() = runTest {
        // An abandoned lookup keeps its thread, Drive client and socket for the whole stall, so
        // a token one is already outstanding for must rejoin it rather than stack an orphan.
        answersWith(grant())
        val resolver = CountingResolver(STALLED_LOOKUP_MS)
        val auth = newManager(resolver = resolver)

        auth.authorize()
        auth.authorize()
        auth.authorize()

        assertEquals(listOf("token-1"), resolver.tokensAsked)
    }

    @Test
    fun `the consent result shares the lookup an earlier authorize left outstanding`() = runTest {
        // The consent path reaches accountMatchesPin too, and a connect attempt that timed out
        // is exactly what the user answers by granting consent - so it is the likeliest pair of
        // callers to stack two orphans. The pin is also written once, however many watchers the
        // shared lookup ends up with.
        answersWith(grant())
        val resolver = CountingResolver(STALLED_LOOKUP_MS)
        val auth = newManager(resolver = resolver)
        auth.authorize()

        every { client.resultFromIntent(any()) } returns grant()
        auth.handleAuthorizationResult(mockk(relaxed = true))

        assertEquals(listOf("token-1"), resolver.tokensAsked)

        advanceUntilIdle()

        coVerify(exactly = 1) { preferences.setDriveAccount("acct-1", "a@x.com") }
    }

    @Test
    fun `a disconnect and reconnect rejoins the lookup still outstanding`() = runTest {
        // Disconnect-reconnect is what a user does when a connect appears to hang, so it is the
        // likeliest way to stack orphans. Teardown deliberately drops nothing: forgetting a
        // running lookup would not stop the orphan and would restart it on the next tap.
        answersWith(grant())
        val resolver = CountingResolver(STALLED_LOOKUP_MS)
        val auth = newManager(resolver = resolver)
        auth.authorize()

        auth.signOut()
        auth.authorize()

        assertEquals(listOf("token-1"), resolver.tokensAsked)
    }

    @Test
    fun `a lookup outstanding past the reuse window is asked again`() = runTest {
        // The bound on rejoining: an orphan can outlive its usefulness by minutes, and a
        // network that recovered meanwhile can only pin if something asks on a fresh socket.
        answersWith(grant())
        val resolver = CountingResolver(STALLED_LOOKUP_MS)
        val auth = newManager(resolver = resolver)
        auth.authorize()

        every { SystemClock.elapsedRealtime() } returns 1_000L + LOOKUP_REUSE_WINDOW_MS
        auth.authorize()

        assertEquals(listOf("token-1", "token-1"), resolver.tokensAsked)
    }

    @Test
    fun `a different token gets its own lookup`() = runTest {
        // Sharing is per token, not global: a token from another grant has another account
        // behind it, and answering for it from the first one's lookup is the drift this class
        // exists to catch.
        val resolver = CountingResolver(STALLED_LOOKUP_MS)
        val auth = newManager(resolver = resolver)

        answersWith(grant(token = "token-1"))
        auth.authorize()
        answersWith(grant(token = "token-2"))
        auth.authorize()

        assertEquals(listOf("token-1", "token-2"), resolver.tokensAsked)
    }

    @Test
    fun `a lookup that has already answered is not reused by the next authorize`() = runTest {
        // Only outstanding lookups are shared, never answers: a verdict reached under one grant
        // must not be read back under a later one.
        answersWith(grant())
        val resolver = CountingResolver(durationMs = 0L)
        val auth = newManager(resolver = resolver)

        auth.authorize()
        advanceUntilIdle()
        auth.authorize()

        assertEquals(listOf("token-1", "token-1"), resolver.tokensAsked)
    }

    @Test
    fun `a Play Services call that never answers does not hold the session`() = runTest {
        // The identity lookup is not the only slow call under sessionMutex. Leaving this one
        // unbounded would reproduce #102 through the other half of authorize().
        coEvery { client.authorize(any()) } coAnswers { awaitCancellation() }
        val auth = newManager()

        val outcome = auth.authorize()

        assertEquals(DriveAuthManager.AuthorizationOutcome.Failed, outcome)
        assertFalse(auth.isAuthorized.value)
        // The lock is free: a second caller gets its own answer rather than parking forever.
        assertEquals(DriveAuthManager.AuthorizationOutcome.Failed, auth.authorize())
    }

    @Test
    fun `a token refresh that never answers gives up rather than blocking the request`() =
        runTest {
            // This one runs inside runBlocking in the Drive request initializer, so a call that
            // never returns blocks the thread - and SavedRecordingUploader's single upload mutex.
            answersWith(grant())
            val auth = newManager(resolver = resolverFor(DriveAccountIdentity("acct-1", "a@x.com")))
            auth.authorize()

            // Past the 45-minute cache, so the next read has to re-authorize.
            every { SystemClock.elapsedRealtime() } returns 1_000L + (46 * 60 * 1000L)
            coEvery { client.authorize(any()) } coAnswers { awaitCancellation() }

            assertNull(auth.validToken(forceRefresh = true))
        }

    private companion object {
        /** Longer than any user waits, and far longer than the bound the lookup now carries. */
        const val STALLED_LOOKUP_MS = 320_000L

        /** Mirrors `DriveAuthManager.IDENTITY_LOOKUP_TIMEOUT_MS`, which is private. */
        const val IDENTITY_LOOKUP_BUDGET_MS = 10_000L

        /** Mirrors `DriveAuthManager.LOOKUP_REUSE_WINDOW_MS`, which is private. */
        const val LOOKUP_REUSE_WINDOW_MS = 60_000L

        /** Mirrors the manager's bound on a single Play Services call. */
        const val PLAY_SERVICES_BUDGET_MS = 30_000L

        /** The assertion is about orders of magnitude, not an exact schedule. */
        const val SLACK_MS = 1_000L
    }
}
