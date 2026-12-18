package com.backrecorderapp.domain

import com.backrecorderapp.data.billing.BillingRepository
import com.backrecorderapp.data.billing.SubscriptionStatus
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.ComplimentaryAccessStore
import com.backrecorderapp.data.segment.SegmentManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SubscriptionGateTest {

    private lateinit var billingRepository: BillingRepository
    private lateinit var complimentaryAccessStore: ComplimentaryAccessStore
    private lateinit var complimentaryGranted: MutableStateFlow<Boolean>
    private lateinit var billingResolved: MutableStateFlow<Boolean>
    private lateinit var segmentManager: SegmentManager
    private lateinit var subscriptionGate: SubscriptionGate

    @Before
    fun setup() {
        billingRepository = mockk()
        complimentaryAccessStore = mockk()
        complimentaryGranted = MutableStateFlow(false)
        billingResolved = MutableStateFlow(false)
        every { complimentaryAccessStore.granted } returns complimentaryGranted
        coEvery { complimentaryAccessStore.isGranted() } answers { complimentaryGranted.value }
        every { billingRepository.statusResolved } returns billingResolved
        segmentManager = continuouslyRecordingSegmentManager()
        subscriptionGate = gateOver(segmentManager)
    }

    private fun gateOver(segments: SegmentManager) = SubscriptionGate(
        billingRepository,
        complimentaryAccessStore,
        segments,
        CoroutineScope(UnconfinedTestDispatcher())
    )

    private fun segment(id: String, start: Long, end: Long) = SegmentEntity(
        id = id,
        filePath = "/$id.m4a",
        waveformPath = "/$id.bin",
        startTime = start,
        endTime = end,
        durationMs = end - start,
        isComplete = true
    )

    /** The gate over a real [SegmentManager] reading [rows], so recorded time is really measured. */
    private fun gateOverRows(vararg rows: SegmentEntity): SubscriptionGate {
        val dao = mockk<SegmentDao>()
        coEvery { dao.getSegmentsInRange(any(), any()) } answers {
            rows.filter {
                (it.endTime >= firstArg<Long>() || !it.isComplete) && it.startTime <= secondArg<Long>()
            }
        }
        return gateOver(SegmentManager(mockk(relaxed = true), dao, mockk()))
    }

    @Test
    fun `free user can still save the last 15 recorded minutes an hour after recording stopped`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.FREE
        val stoppedAt = System.currentTimeMillis() - 60 * 60_000L
        val gate = gateOverRows(
            segment("a", stoppedAt - 30 * 60_000L, stoppedAt - 15 * 60_000L),
            segment("b", stoppedAt - 15 * 60_000L, stoppedAt)
        )

        val result = gate.checkSaveAccess(stoppedAt - 15 * 60_000L, stoppedAt)

        assertTrue(result is GateResult.Allowed)
    }

    @Test
    fun `a live recording's open segment counts up to now`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.FREE
        val now = System.currentTimeMillis()
        val openStart = now - 10 * 60_000L
        val gate = gateOverRows(
            segment("before", now - 2 * 60 * 60_000L, now - 60 * 60_000L),
            segment("open", openStart, openStart).copy(endTime = 0L, durationMs = 0L, isComplete = false)
        )

        // Ten live minutes plus five before the pause.
        assertTrue(gate.checkSaveAccess(now - 60 * 60_000L - 5 * 60_000L, now) is GateResult.Allowed)
        // Ten live minutes plus ten before it.
        assertTrue(gate.checkSaveAccess(now - 60 * 60_000L - 10 * 60_000L, now) is GateResult.Blocked)
    }

    @Test
    fun `free user is held to 15 recorded minutes even when they span a pause`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.FREE
        val now = System.currentTimeMillis()
        val gate = gateOverRows(
            segment("before", now - 3 * 60 * 60_000L, now - 2 * 60 * 60_000L),
            segment("after", now - 10 * 60_000L, now)
        )

        // 10 recorded minutes after the pause plus 5 before it: within the limit.
        assertTrue(gate.checkSaveAccess(now - 2 * 60 * 60_000L - 5 * 60_000L, now) is GateResult.Allowed)
        // 10 after plus 10 before is 20 recorded minutes, whatever the clock says.
        assertTrue(gate.checkSaveAccess(now - 2 * 60 * 60_000L - 10 * 60_000L, now) is GateResult.Blocked)
    }

    @Test
    fun `free user can save within 15 minute window`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.FREE

        val now = System.currentTimeMillis()
        val startTime = now - (10 * 60 * 1000) // 10 minutes ago
        val endTime = now

        val result = subscriptionGate.checkSaveAccess(startTime, endTime)
        assertTrue(result is GateResult.Allowed)
    }

    @Test
    fun `free user blocked when start is well beyond free window`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.FREE

        val now = System.currentTimeMillis()
        val startTime = now - (20 * 60 * 1000) // 20 minutes ago
        val endTime = now

        val result = subscriptionGate.checkSaveAccess(startTime, endTime)
        assertTrue(result is GateResult.Blocked)
        assertEquals(
            BlockReason.SAVE_RANGE_EXCEEDS_FREE_LIMIT,
            (result as GateResult.Blocked).reason
        )
    }

    @Test
    fun `premium user can save any time range`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.ACTIVE

        val now = System.currentTimeMillis()
        val startTime = now - (2 * 60 * 60 * 1000) // 2 hours ago
        val endTime = now

        val result = subscriptionGate.checkSaveAccess(startTime, endTime)
        assertTrue(result is GateResult.Allowed)
    }

    @Test
    fun `trial user can save any time range`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.TRIAL

        val now = System.currentTimeMillis()
        val startTime = now - (2 * 60 * 60 * 1000) // 2 hours ago
        val endTime = now

        val result = subscriptionGate.checkSaveAccess(startTime, endTime)
        assertTrue(result is GateResult.Allowed)
    }

    @Test
    fun `free user blocked from cloud access`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.FREE

        val result = subscriptionGate.checkCloudAccess()
        assertTrue(result is GateResult.Blocked)
        assertEquals(
            BlockReason.CLOUD_STORAGE_PREMIUM_ONLY,
            (result as GateResult.Blocked).reason
        )
    }

    @Test
    fun `premium user allowed cloud access`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.ACTIVE

        val result = subscriptionGate.checkCloudAccess()
        assertTrue(result is GateResult.Allowed)
    }

    @Test
    fun `expired user blocked from cloud access`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.EXPIRED

        val result = subscriptionGate.checkCloudAccess()
        assertTrue(result is GateResult.Blocked)
    }

    @Test
    fun `free user at exactly 15 minutes ago is allowed thanks to grace period`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.FREE

        val now = System.currentTimeMillis()
        val startTime = now - (15 * 60 * 1000) // exactly 15 minutes ago
        val endTime = now

        val result = subscriptionGate.checkSaveAccess(startTime, endTime)
        assertTrue(result is GateResult.Allowed)
    }

    @Test
    fun `free user with 15 min selection plus in-progress seconds is allowed`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.FREE

        val now = System.currentTimeMillis()
        // Start 15 min ago, end includes 45 extra seconds from in-progress minute
        val startTime = now - (15 * 60 * 1000)
        val endTime = now + 45_000

        val result = subscriptionGate.checkSaveAccess(startTime, endTime)
        assertTrue(result is GateResult.Allowed)
    }

    /**
     * The pure overload is what SettingsScreen and SettingsViewModel call directly, so the whole
     * truth table is pinned here rather than only the paths the suspending gate happens to take.
     */
    @Test
    fun `the pure rule ORs the complimentary term over every status`() {
        SubscriptionStatus.entries.forEach { status ->
            assertTrue(status.name, SubscriptionGate.isPremium(status, complimentary = true))
        }
        assertTrue(SubscriptionGate.isPremium(SubscriptionStatus.ACTIVE, complimentary = false))
        assertTrue(SubscriptionGate.isPremium(SubscriptionStatus.TRIAL, complimentary = false))
        assertFalse(SubscriptionGate.isPremium(SubscriptionStatus.FREE, complimentary = false))
        assertFalse(SubscriptionGate.isPremium(SubscriptionStatus.EXPIRED, complimentary = false))
    }

    @Test
    fun `complimentary access saves any time range while billing still reads FREE`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.FREE
        complimentaryGranted.value = true

        val now = System.currentTimeMillis()
        val result = subscriptionGate.checkSaveAccess(now - (2 * 60 * 60 * 1000), now)

        assertTrue(result is GateResult.Allowed)
    }

    @Test
    fun `complimentary access allows cloud even when the subscription has expired`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.EXPIRED
        complimentaryGranted.value = true

        assertTrue(subscriptionGate.checkCloudAccess() is GateResult.Allowed)
    }

    @Test
    fun `complimentary access resolves entitlement without waiting for Play`() = runTest {
        complimentaryGranted.value = true

        assertTrue(subscriptionGate.statusResolved.value)
    }

    @Test
    fun `entitlement is unresolved while neither term has answered`() = runTest {
        assertFalse(subscriptionGate.statusResolved.value)
    }

    @Test
    fun `billing resolving alone still resolves entitlement`() = runTest {
        billingResolved.value = true

        assertTrue(subscriptionGate.statusResolved.value)
    }

    @Test
    fun `free user blocked when start is 17 minutes ago`() = runTest {
        coEvery { billingRepository.getSubscriptionStatus() } returns SubscriptionStatus.FREE

        val now = System.currentTimeMillis()
        // 17 minutes ago is safely past the 16-minute grace boundary (15 min limit +
        // 1 min grace), avoiding a same-millisecond race with the gate's own clock read.
        val startTime = now - (17 * 60 * 1000)
        val endTime = now

        val result = subscriptionGate.checkSaveAccess(startTime, endTime)
        assertTrue(result is GateResult.Blocked)
        assertEquals(
            BlockReason.SAVE_RANGE_EXCEEDS_FREE_LIMIT,
            (result as GateResult.Blocked).reason
        )
    }
}
