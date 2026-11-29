package com.backrecorderapp.data.billing

import android.app.Activity
import android.util.Log
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.backrecorderapp.analytics.Analytics
import com.backrecorderapp.di.ApplicationScope
import com.backrecorderapp.diagnostics.CrashReporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/** The real [BillingRepository], backed by the Play Billing client. */
@Singleton
class PlayBillingRepository @Inject constructor(
    clientFactory: BillingClientFactory,
    @ApplicationScope private val appScope: CoroutineScope,
    private val crashReporter: CrashReporter,
    private val analytics: Analytics
) : BillingRepository, PurchasesUpdatedListener {

    companion object {
        private const val TAG = "PlayBilling"

        /**
         * How long connecting and asking Play for the offer may take.
         *
         * Play's callbacks are not guaranteed to arrive at all - the service can be killed or
         * mid-update - and a hand-off that waits forever is the dead button this class exists to
         * prevent. It deliberately does *not* cover showing the sheet: cancelling that after
         * `launchBillingFlow` has already put Play on screen would report a failure over a
         * purchase that is going ahead.
         */
        private const val PREPARE_TIMEOUT_MS = 20_000L

        /**
         * How long a caller may wait for [purchaseMutex] before reporting that billing is busy.
         *
         * Timed apart from [PREPARE_TIMEOUT_MS] so that busy and unavailable stay different
         * answers; [PurchaseFailure.BILLING_BUSY] says why that matters.
         *
         * Deliberately shorter than [PREPARE_TIMEOUT_MS]. A hand-off holds the client for at
         * most one prepare, so an equal bound would make this outcome a dead heat that never
         * fires - and a waiter stuck behind a Play that is not answering gains nothing by
         * waiting out the full prepare only to be refused anyway. The pair puts the worst case a
         * user can see at 30s, up from 20s, which is the price of not lying about the reason.
         */
        private const val LOCK_WAIT_TIMEOUT_MS = 10_000L

        /**
         * How long one acknowledgement may stay in flight before its token is freed for a later
         * attempt. Play's callback is not guaranteed to arrive, and a token left in flight
         * forever is never retried by any later query - which ends in Play refunding a
         * subscription the user is still paying for.
         */
        private const val ACKNOWLEDGE_TIMEOUT_MS = 60_000L

        /** Launch-time attempts to resolve entitlement before giving up for this session. */
        private const val RESOLVE_ATTEMPTS = 5

        /** Delay before the second resolve attempt; doubled each time after that. */
        private const val RESOLVE_BACKOFF_START_MS = 2_000L
    }

    private val _subscriptionStatus = MutableStateFlow(SubscriptionStatus.FREE)
    override val subscriptionStatus: StateFlow<SubscriptionStatus> =
        _subscriptionStatus.asStateFlow()

    private val _statusResolved = MutableStateFlow(false)

    override val statusResolved: StateFlow<Boolean> = _statusResolved.asStateFlow()

    private val billingClient: BillingClient = clientFactory.create(this)

    /**
     * One hand-off at a time, queued rather than dropped. Two overlapping attempts would open two
     * connections on the one client, which Play answers with an error - so a double tap on a
     * button that felt dead used to produce a false "unavailable" over a purchase that was
     * working. A dropped tap is not an option either: the second caller is often a different
     * screen, and it would be left with nothing to show.
     *
     * The wait for it is bounded by [LOCK_WAIT_TIMEOUT_MS] and reported as
     * [PurchaseFailure.BILLING_BUSY], separately from whatever Play then takes.
     */
    private val purchaseMutex = Mutex()

    /**
     * The connection attempt in progress, so a purchase started while the app-launch [connect] is
     * still connecting waits for that one. Play answers a second concurrent `startConnection`
     * with an error, which would surface as "billing unavailable" seconds before the first
     * connection succeeds.
     *
     * It belongs to no caller: only Play's own callback completes it — barring a `startConnection`
     * that throws, which registered no callback — and a caller that gives up merely takes it out
     * of this slot. See [ensureConnected].
     */
    private val connection = AtomicReference<CompletableDeferred<PurchaseFailure?>?>(null)

    /** Purchase tokens with an acknowledgement already on its way to Play. */
    private val acknowledging: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    /** True while the launch-time resolve ladder or a [refreshEntitlement] is running. */
    private val resolving = AtomicBoolean(false)

    /** Set when [resolveEntitlementIfUnresolved] deferred a connection to the read holding [resolving]. */
    private val connectionDeferred = AtomicBoolean(false)

    override fun connect() {
        // One entitlement read at a time, the ladder and a resume refresh alike - two would race
        // each other's connection attempts for no gain.
        if (!resolving.compareAndSet(false, true)) return

        appScope.launch {
            try {
                var backoff = RESOLVE_BACKOFF_START_MS
                repeat(RESOLVE_ATTEMPTS) { attempt ->
                    // A purchase completing resolves entitlement on its own; nothing left to do.
                    if (_statusResolved.value || resolveEntitlement()) return@launch
                    if (attempt < RESOLVE_ATTEMPTS - 1) {
                        delay(backoff)
                        backoff *= 2
                    }
                }
                Log.w(TAG, "entitlement unresolved after $RESOLVE_ATTEMPTS attempts")
            } finally {
                releaseResolving()
            }
        }
    }

    override fun refreshEntitlement() {
        if (!resolving.compareAndSet(false, true)) return

        appScope.launch {
            try {
                if (!resolveEntitlement()) Log.w(TAG, "entitlement refresh unanswered; keeping the last one")
            } finally {
                releaseResolving()
            }
        }
    }

    private fun releaseResolving() {
        resolving.set(false)
        // A connection that came up during the read's last attempt - its OK racing that attempt's
        // timeout, or landing on the main thread before the flag above cleared - was skipped by
        // resolveEntitlementIfUnresolved on the promise that the running read would query. Only
        // then: a read whose own query failed must not fire a second one on every onStart.
        // Each side writes its flag before reading the other's, so a callback racing this
        // release is queried at least once, at worst twice.
        if (connectionDeferred.getAndSet(false) && !_statusResolved.value && billingClient.isReady) {
            resolveEntitlementIfUnresolved()
        }
    }

    /**
     * One connect-and-query attempt, true once entitlement is known.
     *
     * This retries because `statusResolved` is what every gate waiting on billing keys off, and
     * it is only ever set by a query Play actually answered. A single launch-time attempt that
     * timed out left it false for the whole session - so a paying subscriber was refused cloud
     * sync until they restarted the app, which is the opposite of what the gate is for.
     */
    private suspend fun resolveEntitlement(): Boolean {
        val outcome = withTimeoutOrNull(PREPARE_TIMEOUT_MS) { Connection(ensureConnected()) }
        if (outcome == null) {
            Log.w(TAG, "billing connect got no answer within ${PREPARE_TIMEOUT_MS}ms")
            return false
        }
        if (outcome.failure != null) return false
        // Bounded like the connect: an unanswered query would hold [resolving] for the life of
        // the process, and every later refresh would be dropped against it.
        return withTimeoutOrNull(PREPARE_TIMEOUT_MS) { queryPurchasesResolving() } ?: run {
            Log.w(TAG, "queryPurchases got no answer within ${PREPARE_TIMEOUT_MS}ms")
            false
        }
    }

    /** Wraps a nullable failure so a timeout stays distinguishable from success. */
    private class Connection(val failure: PurchaseFailure?)

    private fun purchasesParams(): QueryPurchasesParams = QueryPurchasesParams.newBuilder()
        .setProductType(BillingClient.ProductType.SUBS)
        .build()

    override fun queryPurchases() {
        billingClient.queryPurchasesAsync(purchasesParams()) { result, purchasesList ->
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                updateSubscriptionStatus(purchasesList)
            }
        }
    }

    /** The same query, awaited: true when Play answered and entitlement is now resolved. */
    private suspend fun queryPurchasesResolving(): Boolean = suspendCancellableCoroutine { cont ->
        billingClient.queryPurchasesAsync(purchasesParams()) { result, purchasesList ->
            if (!cont.isActive) {
                // Past its bound, but still the only answer an unresolved session has: dropping
                // it would leave a paying subscriber refused sync whenever Play is slow to start.
                // Once resolved, a late answer may be staler than the one already applied.
                if (result.responseCode == BillingClient.BillingResponseCode.OK && !_statusResolved.value) {
                    updateSubscriptionStatus(purchasesList)
                }
                return@queryPurchasesAsync
            }
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                updateSubscriptionStatus(purchasesList)
                cont.resume(true)
            } else {
                Log.w(TAG, "queryPurchases: ${result.responseCode} ${result.debugMessage}")
                cont.resume(false)
            }
        }
    }

    private fun updateSubscriptionStatus(purchases: List<Purchase>) {
        val activePurchase = purchases.firstOrNull { purchase ->
            purchase.purchaseState == Purchase.PurchaseState.PURCHASED
        }

        _subscriptionStatus.value = if (activePurchase == null) {
            SubscriptionStatus.FREE
        } else {
            SubscriptionStatus.ACTIVE
        }
        _statusResolved.value = true

        acknowledge(purchases)
    }

    /**
     * Play refunds a subscription that is never acknowledged after three days, so a purchase the
     * user has paid for would quietly expire. Nothing acknowledged before, which was harmless
     * only because the Upgrade button never reached Play at all.
     */
    private fun acknowledge(purchases: List<Purchase>) {
        purchases.filter { it.purchaseState == Purchase.PurchaseState.PURCHASED && !it.isAcknowledged }
            .forEach { purchase ->
                // `isAcknowledged` is a snapshot, and the same purchase reaches us from both the
                // purchase callback and the query that follows it, so without this the second
                // one acknowledges a token already in flight and Play rejects it.
                if (!acknowledging.add(purchase.purchaseToken)) return@forEach

                appScope.launch {
                    try {
                        val code = withTimeoutOrNull(ACKNOWLEDGE_TIMEOUT_MS) {
                            acknowledgeNow(purchase.purchaseToken)
                        }
                        if (code == null) {
                            Log.w(TAG, "acknowledgePurchase: no answer within ${ACKNOWLEDGE_TIMEOUT_MS}ms")
                        } else if (code != BillingClient.BillingResponseCode.OK) {
                            Log.w(TAG, "acknowledgePurchase: $code")
                        }
                    } finally {
                        // Freed whatever happened, including a callback that never arrives.
                        // A token stuck in flight is never retried by any later query, and Play
                        // refunds a subscription left unacknowledged for three days - so the
                        // failure mode of keeping it is a user who paid and silently lost it.
                        acknowledging.remove(purchase.purchaseToken)
                    }
                }
            }
    }

    /** Resumes with Play's response code for acknowledging [token]. */
    private suspend fun acknowledgeNow(token: String): Int = suspendCancellableCoroutine { cont ->
        val params = AcknowledgePurchaseParams.newBuilder()
            .setPurchaseToken(token)
            .build()
        billingClient.acknowledgePurchase(params) { result ->
            if (cont.isActive) cont.resume(result.responseCode)
        }
    }

    override fun onPurchasesUpdated(result: BillingResult, purchases: List<Purchase>?) {
        if (result.responseCode == BillingClient.BillingResponseCode.OK && purchases != null) {
            acknowledge(purchases)

            // Play delivers only the purchases from this flow, which is not an entitlement
            // snapshot: handing that list to updateSubscriptionStatus would read FREE - and
            // downgrade a subscriber mid-session - whenever it holds nothing PURCHASED. So it
            // may only ever *upgrade*, and the authoritative read comes from the query below.
            // Without this the user who just paid stays FREE whenever that query fails.
            if (purchases.any { it.purchaseState == Purchase.PurchaseState.PURCHASED }) {
                _subscriptionStatus.value = SubscriptionStatus.ACTIVE
                _statusResolved.value = true
            }
            queryPurchases()
        }
    }

    override suspend fun loadSubscriptionPlans(): PlanQuery =
        try {
            // The lock wait is bounded apart from the Play round trip; see [LOCK_WAIT_TIMEOUT_MS].
            if (!acquirePurchaseLock()) {
                PlanQuery.Unavailable(busyFailure())
            } else {
                try {
                    withTimeoutOrNull(PREPARE_TIMEOUT_MS) { preparePlans() }
                        ?: PlanQuery.Unavailable(
                            reportFailure(
                                PurchaseFailure.BILLING_UNAVAILABLE,
                                "no answer from Play within ${PREPARE_TIMEOUT_MS}ms"
                            )
                        )
                } finally {
                    purchaseMutex.unlock()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // BILLING_UNAVAILABLE rather than LAUNCH_FAILED: nothing was being launched, and
            // telling a tester their product is misconfigured would send them to the wrong fix.
            PlanQuery.Unavailable(
                reportFailure(PurchaseFailure.BILLING_UNAVAILABLE, "billing threw: $e")
            )
        }

    /**
     * Takes [purchaseMutex] within [LOCK_WAIT_TIMEOUT_MS], false when the wait expired.
     *
     * The flag, not `withTimeoutOrNull`'s return value, decides. Acquiring a resource inside a
     * timeout and releasing it outside is the documented way to leak one: the timeout "may happen
     * at any time, even right before the return from inside of the timeout block", so a `lock()`
     * that already returned can still surface as null here. `held` is written only once `lock()`
     * has returned without throwing, so it says what this call actually owns. Cancellation landing
     * *while* `lock()` is suspended needs nothing - the mutex releases itself - but the caller's
     * own cancellation landing after the acquire would unwind above the `finally` that unlocks,
     * hence the `catch`. The leak would be permanent and process-wide: the repository is a
     * `@Singleton`, so every later hand-off and plan load on both screens would report
     * [PurchaseFailure.BILLING_BUSY] for the life of the process - the dead Upgrade button again.
     */
    private suspend fun acquirePurchaseLock(): Boolean {
        var held = false
        try {
            withTimeoutOrNull(LOCK_WAIT_TIMEOUT_MS) {
                purchaseMutex.lock()
                held = true
            }
        } catch (e: CancellationException) {
            if (held) purchaseMutex.unlock()
            throw e
        }
        return held
    }

    /**
     * Neither caller nor holder is necessarily a hand-off — both are as often a plan load — so
     * this does not go through [reportFailure], whose line claims one failed.
     */
    private fun busyFailure(): PurchaseFailure {
        Log.w(TAG, "Billing client held by another call for ${LOCK_WAIT_TIMEOUT_MS}ms")
        return PurchaseFailure.BILLING_BUSY
    }

    private suspend fun preparePlans(): PlanQuery {
        val details = when (val query = connectAndQueryOffer()) {
            is OfferQuery.Failed -> return PlanQuery.Unavailable(query.failure)
            is OfferQuery.Found -> query.details
        }

        // Play knows the product but has nothing to buy it on: no active offer on either base
        // plan, or none this account can take.
        val plans = details.toSubscriptionPlans()
            ?: return PlanQuery.Unavailable(
                reportFailure(
                    PurchaseFailure.PRODUCT_UNAVAILABLE,
                    "no purchasable base plan on ${details.productId}"
                )
            )

        return PlanQuery.Available(plans)
    }

    override suspend fun launchPurchaseFlow(
        activity: Activity,
        plan: SubscriptionPlan
    ): PurchaseFailure? {
        // Bounding the lock wait is safe here for the same reason wrapping the launch is not:
        // this expires strictly before anything of Play's is on screen.
        if (!acquirePurchaseLock()) return busyFailure()

        return try {
            // Only the preparation is timed. A non-null Prepared keeps "the sheet was shown"
            // (null) distinguishable from "nothing came back", which an earlier version
            // conflated - reporting every successful purchase as a timeout.
            val prepared = withTimeoutOrNull(PREPARE_TIMEOUT_MS) { preparePurchase(plan) }

            when (prepared) {
                null -> reportFailure(
                    PurchaseFailure.BILLING_UNAVAILABLE,
                    "no answer from Play within ${PREPARE_TIMEOUT_MS}ms"
                )
                is Prepared.Unavailable -> prepared.failure
                is Prepared.Offer -> showPurchaseSheet(activity, prepared)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A throw out of the Play client (a dead service binding, say) would otherwise
            // reach viewModelScope and take the app down instead of reporting.
            reportFailure(PurchaseFailure.LAUNCH_FAILED, "billing threw: $e")
        } finally {
            purchaseMutex.unlock()
        }
    }

    private sealed interface Prepared {
        data class Offer(
            val details: ProductDetails,
            val offerToken: String,
            val plan: BillingPeriod,
            val trial: Boolean
        ) : Prepared
        data class Unavailable(val failure: PurchaseFailure) : Prepared
    }

    /**
     * Re-resolves [plan] against a fresh product query rather than carrying a token from the
     * chooser.
     *
     * The token and the [ProductDetails] handed to `launchBillingFlow` have to come from the same
     * response, and the chooser's may be minutes old by the time the user has chosen - a stale
     * pair is refused by Play, which is the dead button again. So what is carried across is the
     * *identity* of what the user picked (its base plan and offer id, see [offerForChosenPlan]),
     * not Play's own handles to it.
     */
    private suspend fun preparePurchase(plan: SubscriptionPlan): Prepared {
        val details = when (val query = connectAndQueryOffer()) {
            is OfferQuery.Failed -> return Prepared.Unavailable(query.failure)
            is OfferQuery.Found -> query.details
        }

        val offer = details.offerForChosenPlan(plan)
            ?: return Prepared.Unavailable(
                reportFailure(
                    PurchaseFailure.PRODUCT_UNAVAILABLE,
                    "no purchasable offer on base plan ${plan.period.basePlanId}"
                )
            )

        return Prepared.Offer(
            details,
            offer.offerToken,
            plan.period,
            trial = offer.freeTrialPhase() != null
        )
    }

    /** Connects if needed and asks Play for the product, retrying once over a dropped binding. */
    private suspend fun connectAndQueryOffer(): OfferQuery {
        if (!billingClient.isReady) {
            ensureConnected()?.let { return OfferQuery.Failed(reportFailure(it, "connect failed")) }
        }

        val query = queryPremiumOffer()
        if (query !is OfferQuery.Failed || !query.retryable) return query

        // The binding can drop between the isReady check above and this query - the client
        // reports ready right up to the moment it dies, so there is no check that closes the
        // window. Reconnect and ask once more rather than make the user tap through a
        // "billing unavailable" for a service that is back a second later.
        if (ensureConnected() != null) {
            return OfferQuery.Failed(
                reportFailure(query.failure, "reconnect failed after a dropped binding")
            )
        }
        return queryPremiumOffer(isRetry = true)
    }

    /** Null once connected; otherwise the failure to report. */
    private suspend fun ensureConnected(): PurchaseFailure? {
        if (billingClient.isReady) return null

        while (true) {
            val existing = connection.get()
            if (existing != null && !existing.isCompleted) return existing.await()

            val attempt = CompletableDeferred<PurchaseFailure?>()
            if (!connection.compareAndSet(existing, attempt)) continue

            try {
                try {
                    startConnection(attempt)
                } catch (e: Exception) {
                    // A throw here is the one case where no callback was ever registered, so
                    // nothing else can ever answer this attempt. Anyone already awaiting it -
                    // typically the resolve ladder - would otherwise wait out its whole budget
                    // for a connection that was never attempted.
                    if (!attempt.isCompleted) {
                        attempt.complete(connectionFailed("startConnection threw: $e"))
                    }
                }
                return attempt.await()
            } finally {
                // Unpublished, never answered. This caller giving up - a timeout, or its screen
                // going away - says nothing about the `startConnection` it began, which is still
                // outstanding and still owns Play's callback. Answering the attempt here handed
                // every *other* waiter a refusal none of them caused, and the launch-time resolve
                // ladder is usually among them - so `statusResolved` stayed false for the session
                // and CloudSyncManager refused a paying subscriber (#78). Only Play's own
                // callback completes an attempt now, bar the throw handled above. Taking it out
                // of the slot is still needed, or every later caller would join a deferred
                // nothing will ever complete; anyone still awaiting this one is bounded by their
                // own budget and gets the real answer if Play does come back.
                connection.compareAndSet(attempt, null)
            }
        }
    }

    /**
     * A connection can succeed when nothing is left to query entitlement over it: an attempt
     * abandoned by every waiter, answering after the resolve ladder has exhausted its rungs -
     * which on a slow cold start is quick, since each later `startConnection` is refused
     * synchronously while the client is still connecting - or a fresh connection made later by a
     * plan load, which only asks for offers (#119). `connect()` runs its ladder once per process,
     * so without this `statusResolved` stayed false for the session and a paying subscriber was
     * refused cloud sync. A running ladder queries after its own connect, hence `resolving`.
     */
    private fun resolveEntitlementIfUnresolved() {
        if (_statusResolved.value) return
        connectionDeferred.set(true)
        if (resolving.get()) return
        connectionDeferred.set(false)
        appScope.launch {
            try {
                if (withTimeoutOrNull(PREPARE_TIMEOUT_MS) { queryPurchasesResolving() } != true) {
                    Log.w(TAG, "entitlement query after a late connection did not resolve")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "entitlement query after a late connection threw: $e")
            }
        }
    }

    private fun startConnection(pending: CompletableDeferred<PurchaseFailure?>) {
        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    pending.complete(null)
                    resolveEntitlementIfUnresolved()
                } else {
                    pending.complete(
                        connectionFailed("setup: ${result.responseCode} ${result.debugMessage}")
                    )
                }
            }

            override fun onBillingServiceDisconnected() {
                // The service can die while setup is still pending, in which case the callback
                // above never arrives. Answer whoever is waiting rather than let them time out.
                // This listener outlives the attempt, so an ordinary later disconnect lands here
                // too - that one answers nobody and must not be logged as a hand-off failure.
                if (pending.isCompleted) return
                pending.complete(connectionFailed("disconnected before setup finished"))
            }
        })
    }

    private sealed interface OfferQuery {
        data class Found(val details: ProductDetails) : OfferQuery
        /** [retryable] when Play's answer was "the service is not there", not "no such item". */
        data class Failed(val failure: PurchaseFailure, val retryable: Boolean = false) : OfferQuery
    }

    private suspend fun queryPremiumOffer(isRetry: Boolean = false): OfferQuery =
        suspendCancellableCoroutine { cont ->
        val productList = listOf(
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(BillingRepository.PREMIUM_SUBSCRIPTION_ID)
                .setProductType(BillingClient.ProductType.SUBS)
                .build()
        )
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(productList)
            .build()

        billingClient.queryProductDetailsAsync(params) { billingResult, productDetailsResult ->
            if (!cont.isActive) return@queryProductDetailsAsync

            val code = billingResult.responseCode
            if (code != BillingClient.BillingResponseCode.OK) {
                // A dropped connection or a network error is not a Play Console problem, and
                // saying "not available for this account" would send a tester to fix the wrong
                // thing. Only Play's own "no such item" means the product.
                val failure = if (code == BillingClient.BillingResponseCode.ITEM_UNAVAILABLE) {
                    PurchaseFailure.PRODUCT_UNAVAILABLE
                } else {
                    PurchaseFailure.BILLING_UNAVAILABLE
                }
                val retryable = code == BillingClient.BillingResponseCode.SERVICE_DISCONNECTED ||
                    code == BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE
                val detail = "queryProductDetails: $code ${billingResult.debugMessage}"
                // A first attempt that will be retried is not a failure yet; reporting it would
                // record a non-fatal for a hand-off that then succeeds.
                val reported = if (retryable && !isRetry) {
                    Log.w(TAG, "Offer query dropped, retrying: $detail")
                    failure
                } else {
                    reportFailure(failure, detail)
                }
                cont.resume(OfferQuery.Failed(reported, retryable = retryable))
                return@queryProductDetailsAsync
            }

            val details = productDetailsResult.productDetailsList.firstOrNull()
            if (details == null) {
                // Play answered, and has nothing to sell this account: the product id does not
                // exist, is not active, or this build is not on a track that can buy.
                cont.resume(
                    OfferQuery.Failed(
                        reportFailure(
                            PurchaseFailure.PRODUCT_UNAVAILABLE,
                            "no product details for ${BillingRepository.PREMIUM_SUBSCRIPTION_ID}"
                        )
                    )
                )
            } else {
                cont.resume(OfferQuery.Found(details))
            }
        }
    }

    private suspend fun showPurchaseSheet(
        activity: Activity,
        offer: Prepared.Offer
    ): PurchaseFailure? = withContext(Dispatchers.Main) {
        // Preparing crossed a callback, so the screen that asked may be gone by now; launching
        // over a finishing Activity shows nothing and can still answer OK.
        if (activity.isFinishing || activity.isDestroyed) {
            return@withContext reportFailure(
                PurchaseFailure.LAUNCH_FAILED,
                "activity gone before the sheet could be shown"
            )
        }

        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(
                listOf(
                    BillingFlowParams.ProductDetailsParams.newBuilder()
                        .setProductDetails(offer.details)
                        .setOfferToken(offer.offerToken)
                        .build()
                )
            )
            .build()

        // launchBillingFlow must run on the main thread - off it Play answers DEVELOPER_ERROR
        // and no sheet is ever shown. Hence the withContext above.
        val result = billingClient.launchBillingFlow(activity, flowParams)
        if (result.responseCode == BillingClient.BillingResponseCode.OK) {
            analytics.checkoutBegun(offer.plan, offer.trial)
            null
        } else {
            reportFailure(
                PurchaseFailure.LAUNCH_FAILED,
                "launchBillingFlow: ${result.responseCode} ${result.debugMessage}"
            )
        }
    }

    /**
     * Logs a connection-level event and returns what to answer waiters with.
     *
     * Separate from [reportFailure] because a connection is not a hand-off. Since #78 an
     * abandoned attempt is left uncompleted, so an ordinary Play restart afterwards lands in the
     * disconnect callback and `reportFailure` would write "Upgrade hand-off failed" for a hand-off
     * nobody made - into the `Log.w` that `-assumenosideeffects` leaves as release's only evidence
     * (#107). Gating that on whether the attempt is still published was worse: an attempt is
     * unpublished *while still awaited* in exactly the #78 case, so a genuine refusal of those
     * waiters went unlogged. Every connection event is written, saying only what it was.
     */
    private fun connectionFailed(detail: String): PurchaseFailure {
        Log.w(TAG, "Billing connection failed: $detail")
        return PurchaseFailure.BILLING_UNAVAILABLE
    }

    /** Logs the detail the user never sees and returns [failure], so callers can `return` it. */
    private fun reportFailure(failure: PurchaseFailure, detail: String): PurchaseFailure {
        Log.w(TAG, "Upgrade hand-off failed ($failure): $detail")
        // Only the two that mean the app or Play misbehaved: PRODUCT_UNAVAILABLE is a Play
        // Console setting and BILLING_BUSY is ordinary queueing between the two screens.
        if (failure == PurchaseFailure.LAUNCH_FAILED || failure == PurchaseFailure.BILLING_UNAVAILABLE) {
            crashReporter.recordNonFatal(
                IllegalStateException("Upgrade hand-off failed ($failure): $detail"),
                "billing_handoff_failed"
            )
        }
        return failure
    }

    override suspend fun getSubscriptionStatus(): SubscriptionStatus = _subscriptionStatus.value

    override fun getTrialDaysRemaining(): Int {
        return if (_subscriptionStatus.value == SubscriptionStatus.TRIAL) 30 else 0
    }
}
