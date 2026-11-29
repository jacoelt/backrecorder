package com.backrecorderapp.data.billing

import com.backrecorderapp.analytics.Analytics
import com.backrecorderapp.diagnostics.FakeCrashReporter

import android.app.Activity
import android.text.TextUtils
import android.util.Log
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.ProductDetailsResponseListener
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesResponseListener
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryProductDetailsResult
import com.android.billingclient.api.QueryPurchasesParams
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The hand-off to Play, driven through a mocked [BillingClient] (issue #72).
 *
 * This class exists because the logic it covers was previously untestable - `BillingClient` can
 * only be built on a device - and a review found a bug in it that reported every *successful*
 * purchase as a failure. The failure paths are the whole point of the change, so they are worth
 * more here than the happy path alone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayBillingRepositoryTest {

    private companion object {
        const val MONTHLY_TOKEN = "monthly-free-trial-token"
        const val YEARLY_TOKEN = "yearly-free-trial-token"
    }

    private lateinit var client: BillingClient
    private lateinit var activity: Activity

    /** The plan a caller picked in the chooser. */
    private fun plan(
        period: BillingPeriod,
        offerId: String? = "${period.basePlanId}-free-trial"
    ) = SubscriptionPlan(
        period = period,
        offerId = offerId,
        formattedPrice = "ignored",
        priceAmountMicros = 1L,
        priceCurrencyCode = "USD",
        freeTrialDays = 0
    )

    private val monthlyPlan get() = plan(BillingPeriod.MONTHLY)
    private val yearlyPlan get() = plan(BillingPeriod.YEARLY)

    private fun okResult() = result(BillingClient.BillingResponseCode.OK)

    private fun result(code: Int): BillingResult = mockk(relaxed = true) {
        every { responseCode } returns code
        every { debugMessage } returns "mock"
    }

    @Before
    fun setup() {
        // Every failure path logs, and android.util.Log is not implemented on the JVM.
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0

        // BillingFlowParams.build() validates through TextUtils, which is equally absent.
        mockkStatic(TextUtils::class)
        every { TextUtils.isEmpty(any()) } answers { firstArg<CharSequence?>().isNullOrEmpty() }

        // The sheet is launched on the main thread, which the JVM has no dispatcher for.
        Dispatchers.setMain(UnconfinedTestDispatcher())

        client = mockk(relaxed = true)
        activity = mockk(relaxed = true) {
            every { isFinishing } returns false
            every { isDestroyed } returns false
        }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkStatic(Log::class)
        unmockkStatic(TextUtils::class)
    }

    private val crashReporter = FakeCrashReporter()
    private val analytics = mockk<Analytics>(relaxed = true)

    private fun TestScope.createRepository(): PlayBillingRepository {
        val factory = object : BillingClientFactory {
            override fun create(listener: PurchasesUpdatedListener): BillingClient = client
        }
        return PlayBillingRepository(factory, this, crashReporter, analytics)
    }

    /** What the production code asked Play for, captured by [stubProductQuery]. */
    private val queryParams = slot<QueryProductDetailsParams>()

    /** Makes the client answer a product query with [details], or with no product at all. */
    private fun stubProductQuery(details: ProductDetails?, code: Int = BillingClient.BillingResponseCode.OK) {
        val listener = slot<ProductDetailsResponseListener>()
        every {
            client.queryProductDetailsAsync(capture(queryParams), capture(listener))
        } answers {
            val response: QueryProductDetailsResult = mockk(relaxed = true) {
                every { productDetailsList } returns listOfNotNull(details)
            }
            listener.captured.onProductDetailsResponse(result(code), response)
        }
    }

    private fun purchase(
        acknowledged: Boolean,
        state: Int = Purchase.PurchaseState.PURCHASED,
        token: String = "purchase-token"
    ): Purchase = mockk(relaxed = true) {
        every { purchaseState } returns state
        every { isAcknowledged } returns acknowledged
        every { purchaseToken } returns token
    }

    /** Makes the client's entitlement query answer with [purchases]. */
    private fun stubQueryPurchases(vararg purchases: Purchase) {
        val listener = slot<PurchasesResponseListener>()
        every {
            client.queryPurchasesAsync(any<QueryPurchasesParams>(), capture(listener))
        } answers {
            listener.captured.onQueryPurchasesResponse(okResult(), purchases.toList())
        }
    }

    /** One phase of an offer. A trial phase is simply one that costs nothing. */
    private fun phase(
        micros: Long,
        formatted: String,
        period: String,
        currency: String = "USD"
    ): ProductDetails.PricingPhase = mockk(relaxed = true) {
        every { priceAmountMicros } returns micros
        every { formattedPrice } returns formatted
        every { priceCurrencyCode } returns currency
        every { billingPeriod } returns period
    }

    private fun offer(
        basePlanId: String,
        offerId: String?,
        token: String,
        phases: List<ProductDetails.PricingPhase>
    ): ProductDetails.SubscriptionOfferDetails = mockk(relaxed = true) {
        every { this@mockk.basePlanId } returns basePlanId
        every { this@mockk.offerId } returns offerId
        every { offerToken } returns token
        every { pricingPhases } returns mockk(relaxed = true) {
            every { pricingPhaseList } returns phases
        }
    }

    /** The `monthly` base plan with its free-trial offer, as the Play Console has it. */
    private fun monthlyOffer(token: String = MONTHLY_TOKEN) = offer(
        basePlanId = "monthly",
        offerId = "monthly-free-trial",
        token = token,
        phases = listOf(
            phase(0L, "Free", "P1W"),
            phase(2_990_000L, "$2.99", "P1M")
        )
    )

    /** The `yearly` base plan with its free-trial offer: ten months' worth of the monthly one. */
    private fun yearlyOffer(token: String = YEARLY_TOKEN) = offer(
        basePlanId = "yearly",
        offerId = "yearly-free-trial",
        token = token,
        phases = listOf(
            phase(0L, "Free", "P1W"),
            phase(29_900_000L, "$29.90", "P1Y")
        )
    )

    /**
     * The subscription as the Play Console actually has it: two base plans, each with a
     * free-trial offer.
     *
     * `productId` reads the production constant rather than a literal, so the fixture cannot
     * quietly disagree with what the app asks Play for - the disagreement that made the real
     * button refuse every tap until #74.
     */
    private fun premiumProduct(
        offers: List<ProductDetails.SubscriptionOfferDetails>? =
            listOf(monthlyOffer(), yearlyOffer())
    ): ProductDetails = mockk(relaxed = true) {
        every { productId } returns BillingRepository.PREMIUM_SUBSCRIPTION_ID
        every { subscriptionOfferDetails } returns offers
    }

    /**
     * The regression this class was written for: `withTimeoutOrNull` returning null on timeout
     * was indistinguishable from the success path also returning null, so a purchase that
     * reached Play reported "billing unavailable" over the sheet Play had just opened.
     */
    @Test
    fun `a hand-off that reaches Play reports no failure`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct())
        every { client.launchBillingFlow(any(), any()) } returns okResult()

        val failure = createRepository().launchPurchaseFlow(activity, monthlyPlan)

        assertNull("a sheet that opened must not be reported as a failure", failure)
        verify(exactly = 1) { client.launchBillingFlow(activity, any()) }
    }

    @Test
    fun `Play with no offer for this account is a product problem`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(details = null)

        assertEquals(
            PurchaseFailure.PRODUCT_UNAVAILABLE,
            createRepository().launchPurchaseFlow(activity, monthlyPlan)
        )
        verify(exactly = 0) { client.launchBillingFlow(any(), any()) }
        assertEquals(emptyList<String>(), crashReporter.nonFatals.map { it.second })
    }

    @Test
    fun `a product with no purchasable offer is a product problem`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct(offers = null))

        assertEquals(
            PurchaseFailure.PRODUCT_UNAVAILABLE,
            createRepository().launchPurchaseFlow(activity, monthlyPlan)
        )
    }

    /**
     * A dropped connection is not a Play Console problem. Reporting it as one would send a
     * tester to go and check a product that is perfectly well configured.
     */
    @Test
    fun `a failed query is a billing problem, not a product one`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct(), code = BillingClient.BillingResponseCode.SERVICE_DISCONNECTED)

        assertEquals(
            PurchaseFailure.BILLING_UNAVAILABLE,
            createRepository().launchPurchaseFlow(activity, monthlyPlan)
        )
    }

    @Test
    fun `Play refusing the sheet is reported`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct())
        every { client.launchBillingFlow(any(), any()) } returns
            result(BillingClient.BillingResponseCode.DEVELOPER_ERROR)

        assertEquals(
            PurchaseFailure.LAUNCH_FAILED,
            createRepository().launchPurchaseFlow(activity, monthlyPlan)
        )
        assertEquals(listOf("billing_handoff_failed"), crashReporter.nonFatals.map { it.second })
    }

    @Test
    fun `a screen that went away before the sheet is reported, not launched over`() = runTest {
        every { client.isReady } returns true
        every { activity.isDestroyed } returns true
        stubProductQuery(premiumProduct())

        assertEquals(
            PurchaseFailure.LAUNCH_FAILED,
            createRepository().launchPurchaseFlow(activity, monthlyPlan)
        )
        verify(exactly = 0) { client.launchBillingFlow(any(), any()) }
    }

    @Test
    fun `a connection that fails is reported as unavailable`() = runTest {
        every { client.isReady } returns false
        val listener = slot<BillingClientStateListener>()
        every { client.startConnection(capture(listener)) } answers {
            listener.captured.onBillingSetupFinished(
                result(BillingClient.BillingResponseCode.BILLING_UNAVAILABLE)
            )
        }

        assertEquals(
            PurchaseFailure.BILLING_UNAVAILABLE,
            createRepository().launchPurchaseFlow(activity, monthlyPlan)
        )
        assertEquals(listOf("billing_handoff_failed"), crashReporter.nonFatals.map { it.second })
    }

    /**
     * The service can die while setup is still pending, in which case `onBillingSetupFinished`
     * never arrives. Answering from the disconnect callback is what keeps that from being a
     * twenty-second wait ending in a generic timeout.
     */
    @Test
    fun `a disconnect during setup answers the waiting hand-off`() = runTest {
        every { client.isReady } returns false
        val listener = slot<BillingClientStateListener>()
        every { client.startConnection(capture(listener)) } answers {
            listener.captured.onBillingServiceDisconnected()
        }

        assertEquals(
            PurchaseFailure.BILLING_UNAVAILABLE,
            createRepository().launchPurchaseFlow(activity, monthlyPlan)
        )
    }

    /** Play never calling back at all is the dead button this change exists to remove. */
    @Test
    fun `Play never answering times out rather than hanging`() = runTest(StandardTestDispatcher()) {
        every { client.isReady } returns false
        every { client.startConnection(any()) } answers { /* never calls back */ }

        val repository = createRepository()
        val failure = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
        advanceTimeBy(21_000)

        assertEquals(PurchaseFailure.BILLING_UNAVAILABLE, failure.await())
    }

    /**
     * Both taps must reach Play: a tap that is merely dropped leaves the screen that made it
     * with nothing to show, which is the dead button again.
     *
     * Note what this does **not** cover: the two calls serialize on `purchaseMutex`, so the
     * second never races the first into `ensureConnected`. The shared-connection deferred is
     * exercised by `connect()` racing a purchase - the test below it.
     */
    @Test
    fun `a second tap is served rather than dropped`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns false
            val listener = slot<BillingClientStateListener>()
            // Captured and left hanging, so both hand-offs are genuinely in flight at once.
            every { client.startConnection(capture(listener)) } answers { }
            stubProductQuery(premiumProduct())
            every { client.launchBillingFlow(any(), any()) } returns okResult()

            val repository = createRepository()
            val first = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
            val second = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
            runCurrent()

            verify(exactly = 1) { client.startConnection(any()) }

            every { client.isReady } returns true
            listener.captured.onBillingSetupFinished(okResult())

            assertNull(first.await())
            assertNull(second.await())
            verify(exactly = 2) { client.launchBillingFlow(activity, any()) }
            verify(exactly = 1) { client.startConnection(any()) }
        }

    /**
     * The shared-connection deferred, which the test above cannot reach. An Upgrade tap in the
     * first seconds after launch lands while `connect()` is still connecting: it must wait on
     * that attempt rather than issue a second `startConnection`, which Play answers with an
     * error seconds before the first connection succeeds.
     */
    @Test
    fun `a tap during the launch connect joins it instead of opening a second`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns false
            val listener = slot<BillingClientStateListener>()
            every { client.startConnection(capture(listener)) } answers { }
            stubProductQuery(premiumProduct())
            stubQueryPurchases()
            every { client.launchBillingFlow(any(), any()) } returns okResult()

            val repository = createRepository()
            repository.connect()
            runCurrent()
            verify(exactly = 1) { client.startConnection(any()) }

            val tap = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
            runCurrent()
            // Joined the attempt already in flight - no second connection on the one client.
            verify(exactly = 1) { client.startConnection(any()) }

            every { client.isReady } returns true
            listener.captured.onBillingSetupFinished(okResult())
            runCurrent()

            assertNull(tap.await())
            verify(exactly = 1) { client.startConnection(any()) }
            verify(exactly = 1) { client.launchBillingFlow(activity, any()) }
        }

    /**
     * `statusResolved` is what every gate waiting on billing keys off, and only a query Play
     * answered sets it. A single launch-time attempt that timed out left it false for the whole
     * session, so a paying subscriber was refused cloud sync until they restarted the app.
     */
    @Test
    fun `a launch connect that times out is retried until entitlement resolves`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns false
            val listener = slot<BillingClientStateListener>()
            // First attempt is left hanging; later ones connect.
            var attempts = 0
            every { client.startConnection(capture(listener)) } answers {
                if (++attempts > 1) listener.captured.onBillingSetupFinished(okResult())
            }
            stubQueryPurchases(purchase(acknowledged = true))

            val repository = createRepository()
            repository.connect()
            runCurrent()
            assertEquals(false, repository.statusResolved.value)

            // Past the prepare timeout and the first backoff.
            advanceTimeBy(25_000)
            runCurrent()

            assertEquals(true, repository.statusResolved.value)
            assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)
        }

    /** #88: entitlement used to be read once per process, so this stayed FREE until a restart. */
    @Test
    fun `a subscription bought outside the app is picked up on refresh`() = runTest {
        every { client.isReady } returns true
        stubQueryPurchases()
        val repository = createRepository()
        repository.connect()
        runCurrent()
        assertEquals(SubscriptionStatus.FREE, repository.subscriptionStatus.value)

        stubQueryPurchases(purchase(acknowledged = true))
        repository.refreshEntitlement()
        runCurrent()

        assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)
        assertEquals(true, repository.statusResolved.value)
    }

    @Test
    fun `a subscription that lapsed outside the app is dropped on refresh`() = runTest {
        every { client.isReady } returns true
        stubQueryPurchases(purchase(acknowledged = true))
        val repository = createRepository()
        repository.connect()
        runCurrent()
        assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)

        stubQueryPurchases()
        repository.refreshEntitlement()
        runCurrent()

        assertEquals(SubscriptionStatus.FREE, repository.subscriptionStatus.value)
        assertEquals(true, repository.statusResolved.value)
    }

    @Test
    fun `a refresh Play refuses keeps the last entitlement`() = runTest {
        every { client.isReady } returns true
        stubQueryPurchases(purchase(acknowledged = true))
        val repository = createRepository()
        repository.connect()
        runCurrent()

        val listener = slot<PurchasesResponseListener>()
        every { client.queryPurchasesAsync(any<QueryPurchasesParams>(), capture(listener)) } answers {
            listener.captured.onQueryPurchasesResponse(
                result(BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE),
                emptyList()
            )
        }
        repository.refreshEntitlement()
        runCurrent()

        assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)
        assertEquals(true, repository.statusResolved.value)
    }

    @Test
    fun `a refresh while the launch ladder runs does not issue a second query`() =
        runTest(StandardTestDispatcher()) {
            // Held on the query rather than the connect: an unguarded refresh would join a
            // pending connection and look single-flighted without being so.
            every { client.isReady } returns true
            val repository = createRepository()
            repository.connect()
            runCurrent()

            repository.refreshEntitlement()
            runCurrent()

            verify(exactly = 1) { client.queryPurchasesAsync(any<QueryPurchasesParams>(), any()) }
        }

    /**
     * The purchase query had no bound of its own, so one Play never answered would hold the
     * single-flight guard for the rest of the process and every later refresh would be dropped.
     */
    @Test
    fun `a query Play never answers does not block later refreshes`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns true
            val repository = createRepository()
            repository.refreshEntitlement()
            runCurrent()

            advanceTimeBy(25_000)
            runCurrent()
            stubQueryPurchases(purchase(acknowledged = true))
            repository.refreshEntitlement()
            runCurrent()

            assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)
            assertEquals(true, repository.statusResolved.value)
        }

    /** Bounding the query must not cost an unresolved session the only answer Play gave it. */
    @Test
    fun `an answer arriving after the query bound still resolves an unresolved session`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns true
            val listeners = mutableListOf<PurchasesResponseListener>()
            every { client.queryPurchasesAsync(any<QueryPurchasesParams>(), capture(listeners)) } returns Unit
            val repository = createRepository()
            repository.refreshEntitlement()
            runCurrent()
            advanceTimeBy(25_000)
            runCurrent()
            assertEquals(false, repository.statusResolved.value)
            // No connection was deferred to the refresh, so its failure must not fire a second query.
            assertEquals(1, listeners.size)

            listeners.first().onQueryPurchasesResponse(okResult(), listOf(purchase(acknowledged = true)))

            assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)
            assertEquals(true, repository.statusResolved.value)
        }

    @Test
    fun `a late refusal does not resolve an unresolved session`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns true
            val listeners = mutableListOf<PurchasesResponseListener>()
            every { client.queryPurchasesAsync(any<QueryPurchasesParams>(), capture(listeners)) } returns Unit
            val repository = createRepository()
            repository.refreshEntitlement()
            runCurrent()
            advanceTimeBy(25_000)
            runCurrent()

            listeners.first().onQueryPurchasesResponse(
                result(BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE),
                emptyList()
            )

            assertEquals(false, repository.statusResolved.value)
        }

    @Test
    fun `a late answer does not overwrite entitlement already resolved`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns true
            val listeners = mutableListOf<PurchasesResponseListener>()
            every { client.queryPurchasesAsync(any<QueryPurchasesParams>(), capture(listeners)) } returns Unit
            val repository = createRepository()
            repository.refreshEntitlement()
            runCurrent()
            advanceTimeBy(25_000)
            runCurrent()
            val late = listeners.first()
            stubQueryPurchases(purchase(acknowledged = true))
            repository.refreshEntitlement()
            runCurrent()

            late.onQueryPurchasesResponse(okResult(), emptyList())

            assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)
        }

    /**
     * The binding can drop between the `isReady` check and the product query - the client
     * reports ready right up to the moment it dies, so no check closes that window.
     */
    @Test
    fun `a service that drops mid-query is reconnected and asked again`() = runTest {
        every { client.isReady } returns true
        val productListener = slot<ProductDetailsResponseListener>()
        var queries = 0
        every {
            client.queryProductDetailsAsync(any<QueryProductDetailsParams>(), capture(productListener))
        } answers {
            val response: QueryProductDetailsResult = mockk(relaxed = true) {
                every { productDetailsList } returns listOf(premiumProduct())
            }
            val code = if (++queries == 1) {
                BillingClient.BillingResponseCode.SERVICE_DISCONNECTED
            } else {
                BillingClient.BillingResponseCode.OK
            }
            productListener.captured.onProductDetailsResponse(result(code), response)
        }
        every { client.launchBillingFlow(any(), any()) } returns okResult()

        assertNull(createRepository().launchPurchaseFlow(activity, monthlyPlan))
        verify(exactly = 2) { client.queryProductDetailsAsync(any<QueryProductDetailsParams>(), any()) }
        assertEquals(
            "a dropped query that the retry recovers is not a failure",
            emptyList<String>(),
            crashReporter.nonFatals.map { it.second }
        )
    }

    @Test
    fun `a query that drops twice is reported as one non-fatal`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct(), code = BillingClient.BillingResponseCode.SERVICE_DISCONNECTED)

        createRepository().launchPurchaseFlow(activity, monthlyPlan)

        assertEquals(listOf("billing_handoff_failed"), crashReporter.nonFatals.map { it.second })
    }

    /** A product Play genuinely does not have is not retried - that is not a transient error. */
    @Test
    fun `an unavailable product is not retried`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(null, code = BillingClient.BillingResponseCode.ITEM_UNAVAILABLE)

        assertEquals(
            PurchaseFailure.PRODUCT_UNAVAILABLE,
            createRepository().launchPurchaseFlow(activity, monthlyPlan)
        )
        verify(exactly = 1) { client.queryProductDetailsAsync(any<QueryProductDetailsParams>(), any()) }
        assertEquals(emptyList<String>(), crashReporter.nonFatals.map { it.second })
    }

    /**
     * A connection nobody is waiting on any more must not be left in place: the next tap would
     * join a deferred that no callback will ever complete, and no reconnect would be tried.
     */
    @Test
    fun `a tap after an abandoned connection starts a fresh one`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns false
            val listener = slot<BillingClientStateListener>()
            every { client.startConnection(capture(listener)) } answers { }

            val repository = createRepository()
            val abandoned = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
            runCurrent()
            advanceTimeBy(21_000)
            assertEquals(PurchaseFailure.BILLING_UNAVAILABLE, abandoned.await())

            val retry = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
            runCurrent()

            verify(exactly = 2) { client.startConnection(any()) }
            retry.cancel()
        }

    /**
     * The defect #78 reported: the shared attempt belongs to no caller.
     *
     * A caller that gives up used to complete it with a refusal, which was handed to every other
     * waiter instantly while the real `startConnection` was still outstanding. The waiter that
     * matters is the launch-time resolve ladder - `statusResolved` is what every billing gate
     * keys off, and `CloudSyncManager.canSyncNow()` refuses a paying subscriber until it is true.
     */
    @Test
    fun `a caller that gives up does not answer the others waiting on the same connection`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns false
            val listener = slot<BillingClientStateListener>()
            every { client.startConnection(capture(listener)) } answers { }
            stubQueryPurchases(purchase(acknowledged = true))
            stubProductQuery(premiumProduct())
            every { client.launchBillingFlow(any(), any()) } returns okResult()

            val repository = createRepository()
            // The ladder owns the attempt; the tap joins it five seconds in, so the two have
            // different budgets and the ladder's expiry cannot be mistaken for the tap's own.
            repository.connect()
            runCurrent()
            advanceTimeBy(5_000)
            val tap = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
            runCurrent()
            verify(exactly = 1) { client.startConnection(any()) }

            // The ladder's attempt expires at 20s and it backs off. Stop short of
            // RESOLVE_BACKOFF_START_MS after that, so the ladder has not yet started a second
            // connection and `listener` is still the first attempt's.
            advanceTimeBy(16_000)
            assertTrue(tap.isActive)
            verify(exactly = 1) { client.startConnection(any()) }

            // Play answers the connection that was outstanding all along.
            every { client.isReady } returns true
            listener.captured.onBillingSetupFinished(okResult())
            runCurrent()

            assertNull(tap.await())
            verify(exactly = 1) { client.launchBillingFlow(activity, any()) }
            verify(exactly = 1) { client.startConnection(any()) }
        }

    /**
     * The same abandonment from the other side, and the one that cost a paying subscriber cloud
     * sync for the session: the tap owns the attempt and its screen goes away, while the resolve
     * ladder is the one waiting on it.
     *
     * Play answers only the attempt that was actually made, so a ladder pushed off it has
     * nothing to fall back on - which is exactly what being handed the tap's refusal did.
     */
    @Test
    fun `a tap that gives up leaves the resolve ladder on the connection it joined`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns false
            val listener = slot<BillingClientStateListener>()
            var attempts = 0
            every { client.startConnection(capture(listener)) } answers { attempts++ }
            stubQueryPurchases(purchase(acknowledged = true))

            val repository = createRepository()
            val tap = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
            runCurrent()
            repository.connect()
            runCurrent()
            assertEquals(1, attempts)

            tap.cancel()
            runCurrent()

            every { client.isReady } returns true
            listener.captured.onBillingSetupFinished(okResult())
            runCurrent()

            assertEquals(true, repository.statusResolved.value)
            assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)
            assertEquals(1, attempts)
            verify(exactly = 1) { client.queryPurchasesAsync(any<QueryPurchasesParams>(), any()) }
        }

    /**
     * #119: Play binding slowly on a cold start. The first attempt hangs; every later one is
     * refused synchronously because the client is still connecting, so the ladder exhausts its
     * rungs in about a minute. When the first attempt's callback finally lands nobody is
     * awaiting it, yet it must still resolve entitlement; before #119 `statusResolved` stayed
     * false for the process, so a paying subscriber got no cloud sync until they restarted the app.
     */
    @Test
    fun `a connection that succeeds after the resolve ladder gave up still resolves entitlement`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns false
            val listeners = mutableListOf<BillingClientStateListener>()
            every { client.startConnection(any()) } answers {
                val listener = firstArg<BillingClientStateListener>()
                listeners += listener
                if (listeners.size > 1) {
                    listener.onBillingSetupFinished(result(BillingClient.BillingResponseCode.DEVELOPER_ERROR))
                }
            }
            stubQueryPurchases(purchase(acknowledged = true))

            val repository = createRepository()
            repository.connect()
            runCurrent()
            advanceTimeBy(55_000)
            runCurrent()
            verify { Log.w(any(), match<String> { it.startsWith("entitlement unresolved") }) }
            assertEquals(false, repository.statusResolved.value)

            every { client.isReady } returns true
            listeners.first().onBillingSetupFinished(okResult())
            runCurrent()

            assertEquals(true, repository.statusResolved.value)
            assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)
        }

    /**
     * The late OK lands while the ladder's last rung is still running, so the callback skips it
     * on the promise that a rung will query - and no rung follows. The ladder's exit must.
     */
    @Test
    fun `a connection that comes up on the ladder's last rung still resolves entitlement`() =
        runTest(StandardTestDispatcher()) {
            var ready = false
            every { client.isReady } answers { ready }
            val listeners = mutableListOf<BillingClientStateListener>()
            every { client.startConnection(any()) } answers {
                val listener = firstArg<BillingClientStateListener>()
                listeners += listener
                if (listeners.size == 5) {
                    listeners.first().onBillingSetupFinished(okResult())
                    ready = true
                }
                if (listeners.size > 1) {
                    listener.onBillingSetupFinished(result(BillingClient.BillingResponseCode.DEVELOPER_ERROR))
                }
            }
            stubQueryPurchases(purchase(acknowledged = true))

            val repository = createRepository()
            repository.connect()
            runCurrent()
            advanceTimeBy(55_000)
            runCurrent()

            assertEquals(5, listeners.size)
            assertEquals(true, repository.statusResolved.value)
            assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)
        }

    /**
     * A refresh holds the same flag as the ladder, so a late OK landing during it is skipped by
     * the callback on the promise that the refresh will query - which a failed refresh cannot.
     */
    @Test
    fun `a connection that comes up during a failed refresh still resolves entitlement`() =
        runTest(StandardTestDispatcher()) {
            var ready = false
            every { client.isReady } answers { ready }
            val listeners = mutableListOf<BillingClientStateListener>()
            every { client.startConnection(any()) } answers {
                val listener = firstArg<BillingClientStateListener>()
                listeners += listener
                if (listeners.size == 2) {
                    listeners.first().onBillingSetupFinished(okResult())
                    ready = true
                    listener.onBillingSetupFinished(result(BillingClient.BillingResponseCode.DEVELOPER_ERROR))
                }
            }
            stubQueryPurchases(purchase(acknowledged = true))
            val repository = createRepository()
            repository.refreshEntitlement()
            runCurrent()
            advanceTimeBy(25_000)
            runCurrent()
            assertEquals(false, repository.statusResolved.value)

            repository.refreshEntitlement()
            runCurrent()

            assertEquals(2, listeners.size)
            assertEquals(true, repository.statusResolved.value)
            assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)
        }

    /**
     * The other road to #119: every rung refused quickly, so the ladder is over before Play is
     * back. A later plan load then connects normally but only asks for offers.
     */
    @Test
    fun `a connection made after the resolve ladder gave up resolves entitlement`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns false
            var playIsBack = false
            every { client.startConnection(any()) } answers {
                val code = if (playIsBack) {
                    BillingClient.BillingResponseCode.OK
                } else {
                    BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE
                }
                firstArg<BillingClientStateListener>().onBillingSetupFinished(result(code))
            }
            stubQueryPurchases(purchase(acknowledged = true))
            stubProductQuery(premiumProduct())

            val repository = createRepository()
            repository.connect()
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(false, repository.statusResolved.value)

            playIsBack = true
            val load = async { repository.loadSubscriptionPlans() }
            runCurrent()

            assertTrue(load.await() is PlanQuery.Available)
            assertEquals(true, repository.statusResolved.value)
            assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)
        }

    @Test
    fun `a late connection that fails does not query entitlement`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns false
            val listener = slot<BillingClientStateListener>()
            every { client.startConnection(capture(listener)) } answers { }
            stubQueryPurchases(purchase(acknowledged = true))

            val repository = createRepository()
            val abandoned = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
            runCurrent()
            advanceTimeBy(21_000)
            assertEquals(PurchaseFailure.BILLING_UNAVAILABLE, abandoned.await())

            listener.captured.onBillingSetupFinished(result(BillingClient.BillingResponseCode.BILLING_UNAVAILABLE))
            runCurrent()

            assertEquals(false, repository.statusResolved.value)
            verify(exactly = 0) { client.queryPurchasesAsync(any<QueryPurchasesParams>(), any()) }
        }

    @Test
    fun `a late connection does not query again once entitlement is resolved`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns false
            val listener = slot<BillingClientStateListener>()
            every { client.startConnection(capture(listener)) } answers { }
            stubQueryPurchases(purchase(acknowledged = true))

            val repository = createRepository()
            val abandoned = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
            runCurrent()
            advanceTimeBy(21_000)
            assertEquals(PurchaseFailure.BILLING_UNAVAILABLE, abandoned.await())

            repository.onPurchasesUpdated(okResult(), listOf(purchase(acknowledged = true)))
            runCurrent()
            assertEquals(true, repository.statusResolved.value)
            verify(exactly = 1) { client.queryPurchasesAsync(any<QueryPurchasesParams>(), any()) }

            listener.captured.onBillingSetupFinished(okResult())
            runCurrent()

            verify(exactly = 1) { client.queryPurchasesAsync(any<QueryPurchasesParams>(), any()) }
        }

    /**
     * A connection that fails after its starter gave up is still refusing whoever stayed on it,
     * and `Log.w` is the only evidence a release build keeps (#107). An earlier version of #78
     * silenced this by asking whether the attempt was still published — which is false in exactly
     * the case that matters, since an abandoned attempt is unpublished while still awaited.
     */
    @Test
    fun `a connection refused after its starter gave up is still logged`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns false
            val listener = slot<BillingClientStateListener>()
            every { client.startConnection(capture(listener)) } answers { }

            val repository = createRepository()
            val abandoned = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
            runCurrent()
            advanceTimeBy(21_000)
            assertEquals(PurchaseFailure.BILLING_UNAVAILABLE, abandoned.await())

            listener.captured.onBillingServiceDisconnected()

            verify { Log.w(any(), match<String> { it.startsWith("Billing connection failed") }) }
        }

    /**
     * A `startConnection` that throws registered no listener, so no callback can ever answer the
     * attempt it was given. It must be answered on the spot: a waiter that had already joined it
     * would otherwise sit out its whole budget for a connection nobody is attempting.
     */
    @Test
    fun `a connection that throws answers the waiters it can never call back`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns false
            every { client.startConnection(any()) } throws IllegalStateException("dead binder")
            stubQueryPurchases(purchase(acknowledged = true))

            val repository = createRepository()
            val tap = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
            runCurrent()

            // No advanceTimeBy: answered immediately, not after PREPARE_TIMEOUT_MS.
            assertTrue(tap.isCompleted)
            assertEquals(PurchaseFailure.BILLING_UNAVAILABLE, tap.await())
        }

    /** The ladder runs on the application scope, which has no handler: a throw there is fatal. */
    @Test
    fun `a connection that throws does not escape the resolve ladder`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns false
            every { client.startConnection(any()) } throws IllegalStateException("dead binder")
            stubQueryPurchases(purchase(acknowledged = true))

            val repository = createRepository()
            repository.connect()
            advanceTimeBy(60_000)

            assertEquals(false, repository.statusResolved.value)
        }

    /**
     * The other half of #78: a load queued behind the other screen's hand-off used to spend its
     * whole budget on the lock and then report "billing unavailable" over a Play that was never
     * asked anything. Busy is a different word with a different remedy - try again in a moment.
     */
    @Test
    fun `a plan load queued behind a hand-off reports busy, not unavailable`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns true
            // Captured and never answered, so the hand-off holds the client throughout.
            every {
                client.queryProductDetailsAsync(any<QueryProductDetailsParams>(), any())
            } answers { }

            val repository = createRepository()
            val handOff = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
            runCurrent()
            val load = async { repository.loadSubscriptionPlans() }
            // Past LOCK_WAIT_TIMEOUT_MS, short of the holder's PREPARE_TIMEOUT_MS.
            advanceTimeBy(11_000)

            assertEquals(PlanQuery.Unavailable(PurchaseFailure.BILLING_BUSY), load.await())
            assertTrue(handOff.isActive)
            // Busy means Play was never asked - one query, the hand-off's own.
            verify(exactly = 1) {
                client.queryProductDetailsAsync(any<QueryProductDetailsParams>(), any())
            }
            handOff.cancel()
        }

    /** The hand-off had the opposite shape: it waited on the lock with no bound at all. */
    @Test
    fun `a hand-off queued behind another reports busy rather than waiting without end`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns true
            every {
                client.queryProductDetailsAsync(any<QueryProductDetailsParams>(), any())
            } answers { }

            val repository = createRepository()
            val first = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
            runCurrent()
            val second = async { repository.launchPurchaseFlow(activity, yearlyPlan) }
            advanceTimeBy(11_000)

            assertEquals(PurchaseFailure.BILLING_BUSY, second.await())
            verify(exactly = 0) { client.launchBillingFlow(any(), any()) }
            first.cancel()
        }

    /**
     * A lock wait that expires must not leave the lock held: a leak would make every later
     * upgrade on either screen report busy for the life of the process.
     *
     * This pins the waiter that never acquired and the holder's own `finally`. The narrower race
     * - a timeout landing after `lock()` has returned - is what `acquirePurchaseLock`'s `held`
     * flag covers, and no JVM test can schedule it.
     */
    @Test
    fun `a lock wait that expires leaves the client usable`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns true
            val productListener = slot<ProductDetailsResponseListener>()
            var playAnswers = false
            every {
                client.queryProductDetailsAsync(
                    any<QueryProductDetailsParams>(),
                    capture(productListener)
                )
            } answers {
                if (playAnswers) {
                    val response: QueryProductDetailsResult = mockk(relaxed = true) {
                        every { productDetailsList } returns listOf(premiumProduct())
                    }
                    productListener.captured.onProductDetailsResponse(okResult(), response)
                }
            }

            val repository = createRepository()
            val holder = async { repository.launchPurchaseFlow(activity, monthlyPlan) }
            runCurrent()
            val refused = async { repository.loadSubscriptionPlans() }
            advanceTimeBy(11_000)
            assertEquals(
                PlanQuery.Unavailable(PurchaseFailure.BILLING_BUSY),
                refused.await()
            )

            // The holder's own prepare expires and hands the client back.
            advanceTimeBy(10_000)
            assertEquals(PurchaseFailure.BILLING_UNAVAILABLE, holder.await())

            playAnswers = true
            assertTrue(repository.loadSubscriptionPlans() is PlanQuery.Available)
        }

    /**
     * Play refunds a subscription that is never acknowledged within three days. Nothing in the
     * app acknowledged until the Upgrade button started reaching Play at all.
     */
    @Test
    fun `a new purchase is acknowledged exactly once`() = runTest {
        val purchase = purchase(acknowledged = false)
        stubQueryPurchases(purchase)

        val repository = createRepository()
        repository.onPurchasesUpdated(okResult(), listOf(purchase))
        runCurrent()

        verify(exactly = 1) { client.acknowledgePurchase(any(), any()) }
        assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)
    }

    /**
     * Play's acknowledgement callback is not guaranteed to arrive. A token held in flight
     * forever is never retried by any later query, and an unacknowledged subscription is
     * refunded after three days - so the token must be freed even when nothing comes back.
     */
    @Test
    fun `an acknowledgement Play never answers is retried later`() =
        runTest(StandardTestDispatcher()) {
            val purchase = purchase(acknowledged = false)
            stubQueryPurchases(purchase)
            // Relaxed mock: acknowledgePurchase is recorded and its callback never fires.

            val repository = createRepository()
            repository.onPurchasesUpdated(okResult(), listOf(purchase))
            runCurrent()
            verify(exactly = 1) { client.acknowledgePurchase(any(), any()) }

            // Still in flight: a second pass must not send a duplicate.
            repository.onPurchasesUpdated(okResult(), listOf(purchase))
            runCurrent()
            verify(exactly = 1) { client.acknowledgePurchase(any(), any()) }

            advanceTimeBy(61_000)
            runCurrent()

            repository.onPurchasesUpdated(okResult(), listOf(purchase))
            runCurrent()
            verify(exactly = 2) { client.acknowledgePurchase(any(), any()) }
        }

    @Test
    fun `an already acknowledged purchase is left alone`() = runTest {
        val purchase = purchase(acknowledged = true)
        stubQueryPurchases(purchase)

        createRepository().onPurchasesUpdated(okResult(), listOf(purchase))

        verify(exactly = 0) { client.acknowledgePurchase(any(), any()) }
    }

    @Test
    fun `a purchase still pending is not acknowledged`() = runTest {
        val purchase = purchase(acknowledged = false, state = Purchase.PurchaseState.PENDING)
        stubQueryPurchases(purchase)

        val repository = createRepository()
        repository.onPurchasesUpdated(okResult(), listOf(purchase))

        verify(exactly = 0) { client.acknowledgePurchase(any(), any()) }
        assertEquals(SubscriptionStatus.FREE, repository.subscriptionStatus.value)
    }

    /**
     * Play hands `onPurchasesUpdated` only the purchases from that flow, which is not an
     * entitlement snapshot - taking it as one would downgrade a subscriber mid-session.
     */
    @Test
    fun `status comes from a fresh query, not the callback's partial list`() = runTest {
        stubQueryPurchases(purchase(acknowledged = true))

        val repository = createRepository()
        repository.onPurchasesUpdated(okResult(), emptyList())

        verify(exactly = 1) { client.queryPurchasesAsync(any<QueryPurchasesParams>(), any()) }
        assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)
    }

    /**
     * The authoritative read can fail right after a purchase completes. The user has paid by
     * then, so the callback may still upgrade them - it just may never downgrade.
     */
    @Test
    fun `a purchase still counts when the follow-up query fails`() = runTest {
        val listener = slot<PurchasesResponseListener>()
        every { client.queryPurchasesAsync(any<QueryPurchasesParams>(), capture(listener)) } answers {
            listener.captured.onQueryPurchasesResponse(
                result(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED),
                emptyList()
            )
        }

        val repository = createRepository()
        repository.onPurchasesUpdated(okResult(), listOf(purchase(acknowledged = true)))

        assertEquals(SubscriptionStatus.ACTIVE, repository.subscriptionStatus.value)
        assertEquals(true, repository.statusResolved.value)
    }

    @Test
    fun `a billing client that throws is reported rather than crashing the caller`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct())
        every { client.launchBillingFlow(any(), any()) } throws IllegalStateException("dead binder")

        assertEquals(
            PurchaseFailure.LAUNCH_FAILED,
            createRepository().launchPurchaseFlow(activity, monthlyPlan)
        )
    }

    // ---- The plan the user picked (#74) ----

    @Test
    fun `the plans offered are both base plans, priced from Play`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct())

        val query = createRepository().loadSubscriptionPlans()

        val plans = (query as PlanQuery.Available).plans
        assertEquals(listOf(BillingPeriod.MONTHLY, BillingPeriod.YEARLY), plans.plans.map { it.period })
        assertEquals("$2.99", plans.monthly?.formattedPrice)
        assertEquals("$29.90", plans.yearly?.formattedPrice)
        // The trial is read from the free phase, not assumed.
        assertEquals(7, plans.monthly?.freeTrialDays)
        // Ten months' worth of the monthly price.
        assertEquals(16, plans.yearlySavingsPercent)
    }

    /**
     * The whole of #74's second half: buying must use the base plan the user chose, not whichever
     * offer Play returned first. With only the monthly plan on offer, a yearly purchase has to
     * refuse - if it fell back to the first offer it would charge a month the user did not pick,
     * and the same bug in reverse would charge a year.
     */
    @Test
    fun `a plan with no offer is refused rather than silently swapped for another`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct(offers = listOf(monthlyOffer())))

        assertEquals(
            PurchaseFailure.PRODUCT_UNAVAILABLE,
            createRepository().launchPurchaseFlow(activity, yearlyPlan)
        )
        verify(exactly = 0) { client.launchBillingFlow(any(), any()) }
    }

    @Test
    fun `either plan can be bought when Play offers both`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct())
        every { client.launchBillingFlow(any(), any()) } returns okResult()

        val repository = createRepository()

        assertNull(repository.launchPurchaseFlow(activity, yearlyPlan))
        assertNull(repository.launchPurchaseFlow(activity, monthlyPlan))
        verify(exactly = 2) { client.launchBillingFlow(activity, any()) }
    }

    /**
     * Play answering with a product that has no purchasable plan is a Console problem, and must
     * stay distinguishable from a connection one.
     */
    @Test
    fun `a product with no purchasable plan has no chooser to show`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct(offers = null))

        assertEquals(
            PlanQuery.Unavailable(PurchaseFailure.PRODUCT_UNAVAILABLE),
            createRepository().loadSubscriptionPlans()
        )
    }

    @Test
    fun `plans that cannot be loaded report the billing failure, not an empty chooser`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct(), code = BillingClient.BillingResponseCode.ERROR)

        assertEquals(
            PlanQuery.Unavailable(PurchaseFailure.BILLING_UNAVAILABLE),
            createRepository().loadSubscriptionPlans()
        )
    }

    /**
     * The strongest available pin on "the plan the user picked is the one that is bought".
     *
     * With *both* base plans present and only the yearly one purchasable, a monthly purchase
     * must refuse. Any regression that falls back to "whichever offer came first" would launch
     * here instead, and any swap of the two base plan ids would launch the wrong one.
     */
    @Test
    fun `a plan is never substituted when the other one is purchasable`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(
            premiumProduct(offers = listOf(monthlyOffer(token = ""), yearlyOffer()))
        )
        every { client.launchBillingFlow(any(), any()) } returns okResult()

        val repository = createRepository()

        assertEquals(
            PurchaseFailure.PRODUCT_UNAVAILABLE,
            repository.launchPurchaseFlow(activity, monthlyPlan)
        )
        verify(exactly = 0) { client.launchBillingFlow(any(), any()) }

        // The same product, the other plan: proves the refusal above was about the plan and not
        // about the product being unbuyable in general.
        assertNull(repository.launchPurchaseFlow(activity, yearlyPlan))
        verify(exactly = 1) { client.launchBillingFlow(activity, any()) }
    }

    /**
     * A base plan can carry more than one eligible offer, and the chooser's figures came from a
     * specific one. Re-running the trial-first preference over a newer list would be the same
     * unguaranteed ordering this change exists to stop relying on.
     */
    /** The chooser's own resolution: the plan carries the offer its figures came from. */
    @Test
    fun `a plan records the offer it was priced from`() = runTest {
        val promo = offer(
            basePlanId = "monthly",
            offerId = "monthly-promo",
            token = "promo-token",
            phases = listOf(phase(0L, "Free", "P1M"), phase(2_990_000L, "$2.99", "P1M"))
        )
        every { client.isReady } returns true
        stubProductQuery(premiumProduct(offers = listOf(promo, monthlyOffer())))

        val plans = (createRepository().loadSubscriptionPlans() as PlanQuery.Available).plans

        assertEquals("monthly-promo", plans.monthly?.offerId)
    }

    @Test
    fun `plans Play never answers for time out rather than hanging`() =
        runTest(StandardTestDispatcher()) {
            every { client.isReady } returns false
            every { client.startConnection(any()) } answers { /* never calls back */ }

            val repository = createRepository()
            val query = async { repository.loadSubscriptionPlans() }
            advanceTimeBy(21_000)

            assertEquals(
                PlanQuery.Unavailable(PurchaseFailure.BILLING_UNAVAILABLE),
                query.await()
            )
        }

    @Test
    fun `a billing client that throws while loading plans is reported, not crashed`() = runTest {
        every { client.isReady } returns true
        every {
            client.queryProductDetailsAsync(any<QueryProductDetailsParams>(), any())
        } throws IllegalStateException("dead binder")

        assertEquals(
            PlanQuery.Unavailable(PurchaseFailure.BILLING_UNAVAILABLE),
            createRepository().loadSubscriptionPlans()
        )
    }

    /** An offer with no token cannot be bought, so the plan it belongs to is not on offer. */
    @Test
    fun `a base plan whose offer carries no token is not offered`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct(offers = listOf(monthlyOffer(token = ""), yearlyOffer())))

        val plans = (createRepository().loadSubscriptionPlans() as PlanQuery.Available).plans

        assertEquals(listOf(BillingPeriod.YEARLY), plans.plans.map { it.period })
        // One plan on its own has nothing to be cheaper than, so no badge.
        assertNull(plans.yearlySavingsPercent)
    }

    /**
     * The offer token the production code actually handed Play.
     *
     * `BillingFlowParams` publishes no named getter for what it was built with, so this goes
     * through the two accessors Play's own client uses: `zzk()` is the `ProductDetailsParams`
     * list and `zzb()` is that entry's offer token. Both are public methods, so this is not
     * reflection - a rename in a future Play Billing release breaks the build loudly instead of
     * passing silently. Worth that cost: nothing else can see *which* plan was bought, and "the
     * plan the user picked is the plan Play charges" is the guarantee this change exists to make.
     *
     * If this stops compiling after a Play Billing upgrade, re-find the accessors on
     * `BillingFlowParams` and `ProductDetailsParams` with `javap` - do not delete the assertion.
     */
    private fun launchedOfferToken(): String {
        val params = slot<BillingFlowParams>()
        verify(exactly = 1) { client.launchBillingFlow(activity, capture(params)) }
        // No assertion on `zza().productId` here: it would read back the fixture's own stubbed
        // value, which is set from the same constant. `the subscription asked for is the one the
        // Play Console has` pins that off the *query* instead, where it means something.
        val productParams = params.captured.zzk().single() as BillingFlowParams.ProductDetailsParams
        return productParams.zzb() ?: error("no offer token was set on the launched params")
    }

    /**
     * The defect this issue is really about, pinned end to end: before #74 the hand-off took
     * `subscriptionOfferDetails.firstOrNull()`, so the token that reached Play had nothing to do
     * with what the user picked. Counting launches cannot catch that - only reading the token can.
     */
    @Test
    fun `picking monthly sends Play the monthly offer token`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct())
        every { client.launchBillingFlow(any(), any()) } returns okResult()

        assertNull(createRepository().launchPurchaseFlow(activity, monthlyPlan))

        assertEquals(MONTHLY_TOKEN, launchedOfferToken())
    }

    /**
     * The other direction, and the expensive one: yearly is listed *second* in the fixture, so a
     * regression to taking the first offer passes the monthly test above and fails this one -
     * which is exactly the charge-them-for-a-year mistake the issue asks to make impossible.
     */
    @Test
    fun `picking yearly sends Play the yearly offer token`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct())
        every { client.launchBillingFlow(any(), any()) } returns okResult()

        assertNull(createRepository().launchPurchaseFlow(activity, yearlyPlan))

        assertEquals(YEARLY_TOKEN, launchedOfferToken())
    }

    /**
     * A base plan may carry several offers the account can take. The purchase re-resolves against
     * a fresh query, so it has to re-find the offer the chooser priced - by `offerId`, not by the
     * preference rule, which would pick a different one here.
     *
     * The promo is listed first *and* carries a trial, so "first offer" and "first offer with a
     * trial" both resolve to it. Only honouring the recorded `offerId` gets this right.
     */
    @Test
    fun `the offer the user was priced from beats the one the preference rule would pick`() =
        runTest {
            val promo = offer(
                basePlanId = "monthly",
                offerId = "monthly-promo",
                token = "promo-token",
                phases = listOf(phase(0L, "Free", "P1W"), phase(1_990_000L, "$1.99", "P1M"))
            )
            every { client.isReady } returns true
            stubProductQuery(premiumProduct(offers = listOf(promo, monthlyOffer())))
            every { client.launchBillingFlow(any(), any()) } returns okResult()

            assertNull(createRepository().launchPurchaseFlow(activity, monthlyPlan))

            assertEquals(
                "the recorded offer must win, not the first eligible one",
                MONTHLY_TOKEN,
                launchedOfferToken()
            )
        }

    /**
     * The one fact in this file that no fake can establish and no amount of mocking can check:
     * the product id must be the one the Play Console actually has. Every fixture here reads the
     * constant, so they agree with it whatever it says - including the `premium` that made every
     * Upgrade tap come back ITEM_UNAVAILABLE. A literal is the only trip wire available.
     *
     * It still cannot prove the Play Console agrees. Only a device on a real account can.
     */
    @Test
    fun `the subscription asked for is the one the Play Console has`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct())
        every { client.launchBillingFlow(any(), any()) } returns okResult()

        createRepository().launchPurchaseFlow(activity, monthlyPlan)

        // The id Play was actually asked for, read off the captured params rather than off the
        // constant - the fixtures all read the constant, so they agree with it whatever it says.
        assertEquals(listOf("main_subscription"), queriedProductIds())
        assertEquals("main_subscription", BillingRepository.PREMIUM_SUBSCRIPTION_ID)
    }

    /** The product ids on the query the production code built. */
    private fun queriedProductIds(): List<String?> =
        (queryParams.captured.zza() as List<*>).map {
            (it as QueryProductDetailsParams.Product).zza()
        }

    /**
     * A base plan that has vanished from Play fails closed.
     *
     * The purchase re-resolves against a fresh query, so the chooser's plan may no longer be
     * there. Moving the user to the base plan that *is* there would be the arbitrary charge this
     * issue exists to prevent, so nothing is launched at all and the refusal is reported.
     */
    @Test
    fun `a refused plan never reaches Play at all`() = runTest {
        every { client.isReady } returns true
        // Only the yearly base plan exists; the user picked monthly.
        stubProductQuery(premiumProduct(offers = listOf(yearlyOffer())))
        every { client.launchBillingFlow(any(), any()) } returns okResult()

        val failure = createRepository().launchPurchaseFlow(activity, monthlyPlan)

        assertEquals(PurchaseFailure.PRODUCT_UNAVAILABLE, failure)
        verify(exactly = 0) { client.launchBillingFlow(any(), any()) }
    }

    @Test
    fun `a sheet that opened is reported as a checkout for the chosen plan (issue 130)`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct())
        every { client.launchBillingFlow(any(), any()) } returns okResult()

        createRepository().launchPurchaseFlow(activity, yearlyPlan)

        verify(exactly = 1) { analytics.checkoutBegun(BillingPeriod.YEARLY, trial = true) }
    }

    @Test
    fun `a checkout on an offer with no trial says so (issue 130)`() = runTest {
        every { client.isReady } returns true
        val paidYearly = offer(
            basePlanId = "yearly",
            offerId = null,
            token = YEARLY_TOKEN,
            phases = listOf(phase(29_900_000L, "$29.90", "P1Y"))
        )
        stubProductQuery(premiumProduct(offers = listOf(paidYearly)))
        every { client.launchBillingFlow(any(), any()) } returns okResult()

        createRepository().launchPurchaseFlow(activity, plan(BillingPeriod.YEARLY, offerId = null))

        verify(exactly = 1) { analytics.checkoutBegun(BillingPeriod.YEARLY, trial = false) }
    }

    @Test
    fun `a sheet Play refused is not reported as a checkout (issue 130)`() = runTest {
        every { client.isReady } returns true
        stubProductQuery(premiumProduct())
        every { client.launchBillingFlow(any(), any()) } returns
            result(BillingClient.BillingResponseCode.DEVELOPER_ERROR)

        createRepository().launchPurchaseFlow(activity, monthlyPlan)

        verify(exactly = 0) { analytics.checkoutBegun(any(), any()) }
    }
}
