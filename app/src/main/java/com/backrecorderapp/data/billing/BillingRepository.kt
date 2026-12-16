package com.backrecorderapp.data.billing

import android.app.Activity
import kotlinx.coroutines.flow.StateFlow

enum class SubscriptionStatus {
    FREE, TRIAL, ACTIVE, EXPIRED
}

/**
 * Why a hand-off to Play never reached the purchase sheet.
 *
 * Reported so the user is told something, and so a tester can tell a Play Console
 * misconfiguration (no such product, no offer on the base plan, an account not on a track that
 * can buy) from a connection problem.
 */
enum class PurchaseFailure {
    /** The billing client could not connect, or did not answer. */
    BILLING_UNAVAILABLE,

    /**
     * Play has no purchasable offer for [BillingRepository.PREMIUM_SUBSCRIPTION_ID] - either none
     * at all, or none on the base plan the user picked.
     */
    PRODUCT_UNAVAILABLE,

    /** Play refused to show the purchase sheet, or there was no live screen to show it over. */
    LAUNCH_FAILED,

    /**
     * Another billing operation — a hand-off, or a plan load — held the one Play client for too
     * long, so this one never asked Play anything.
     *
     * Its own outcome rather than [BILLING_UNAVAILABLE] because the two send the user somewhere
     * different: nothing is wrong with billing, and trying again in a moment works. Both screens
     * offer the upgrade over one `@Singleton` repository, so queueing is ordinary.
     */
    BILLING_BUSY
}

/**
 * Entitlement seam. The app only ever asks what the subscription *is* - purchases happen in the
 * Play Store, not in-app - so this interface reports status and hands the purchase flow to Play.
 *
 * Its own interface, bound in [com.backrecorderapp.di.BillingModule], so instrumented tests can
 * replace just this binding with `@TestInstallIn(replaces = [BillingModule::class])`. A real Play
 * connection cannot resolve on a CI emulator, and without the seam every gated flow would read
 * FREE whatever the test intended.
 */
interface BillingRepository {

    companion object {
        /**
         * The subscription as the Play Console names it.
         *
         * This read `premium` until #74. No such product exists, so Play answered every Upgrade
         * tap with ITEM_UNAVAILABLE - the dead button #72 made visible but could not fix.
         * No app test can catch a drift here, since every test fakes billing: the read-only
         * `subscription-check.yml` job compares the Play Console with
         * `distribution/subscriptions.properties`, and `SubscriptionIdsTest` ties this constant to it.
         */
        const val PREMIUM_SUBSCRIPTION_ID = "main_subscription"
    }

    val subscriptionStatus: StateFlow<SubscriptionStatus>

    /**
     * False until a purchase query has actually answered. Until then [subscriptionStatus] is only
     * its FREE default, so gating a premium feature on it would block a paying subscriber.
     */
    val statusResolved: StateFlow<Boolean>

    fun connect()

    fun queryPurchases()

    /**
     * Asks Play for entitlement again, so a subscription bought, restored or lapsed in the Play
     * Store while the app was in the background is seen without a process restart (#88). A
     * refresh that gets no answer leaves the last known entitlement in place, and one asked for
     * while another read is already running is dropped rather than queued.
     */
    fun refreshEntitlement()

    /**
     * Asks Play what this account can buy, so the chooser can show real prices before any sheet
     * opens. Separate from [launchPurchaseFlow] because the plan is the user's to choose.
     */
    suspend fun loadSubscriptionPlans(): PlanQuery

    /**
     * Puts the user in front of Play's purchase sheet for [plan], and answers the caller rather
     * than broadcasting: null when the sheet was shown, otherwise why it was not.
     *
     * [plan] comes from [loadSubscriptionPlans] and is required rather than optional: there is no
     * default plan to fall back on that would not be an arbitrary charge.
     *
     * The result goes back to the one screen that asked for it. An earlier version published
     * failures on a shared flow, which both view models collected - so a refusal in settings also
     * latched a snackbar on the main screen that fired whenever the user next went back.
     *
     * Always returns, including when Play never calls back. A hand-off that hangs is the dead
     * button this method exists to prevent.
     */
    suspend fun launchPurchaseFlow(activity: Activity, plan: SubscriptionPlan): PurchaseFailure?

    suspend fun getSubscriptionStatus(): SubscriptionStatus

    fun getTrialDaysRemaining(): Int
}
