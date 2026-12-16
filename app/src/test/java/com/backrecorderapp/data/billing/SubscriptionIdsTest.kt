package com.backrecorderapp.data.billing

import java.io.File
import java.util.Properties
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The ids the app buys must be the ones `.github/workflows/subscription-check.yml` holds the Play
 * Console to (#230): a constant renamed without the file would leave that check guarding a product
 * the app no longer asks for.
 */
class SubscriptionIdsTest {

    private val expected = Properties().apply {
        // Gradle runs unit tests from the module directory.
        File("../distribution/subscriptions.properties").reader().use { load(it) }
    }

    @Test
    fun productIdMatchesTheCheckedFile() {
        assertEquals(expected.getProperty("product_id"), BillingRepository.PREMIUM_SUBSCRIPTION_ID)
    }

    @Test
    fun basePlanIdsMatchTheCheckedFile() {
        assertEquals(
            expected.getProperty("base_plans").split(",").map { it.trim() }.toSet(),
            BillingPeriod.entries.map { it.basePlanId }.toSet()
        )
    }
}
