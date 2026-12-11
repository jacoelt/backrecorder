package com.backrecorderapp.analytics

import android.util.Log
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.ConsentRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AnalyticsConsentGateTest {

    private val tracker = FakeAnalyticsTracker()

    @Before
    fun setup() {
        mockkStatic(Log::class)
        every { Log.e(any(), any(), any()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    private fun repositoryOver(marketing: Flow<Boolean>): ConsentRepository {
        val preferences = mockk<AppPreferences>(relaxed = true)
        every { preferences.marketingConsent } returns marketing
        return ConsentRepository(preferences)
    }

    private fun startGate(marketing: Flow<Boolean>) =
        AnalyticsConsentGate(
            repositoryOver(marketing),
            tracker,
            CoroutineScope(UnconfinedTestDispatcher())
        ).start()

    @Test
    fun `collection stays off when marketing consent was never given`() {
        startGate(MutableStateFlow(false))

        assertEquals(listOf(false), tracker.collectionStates)
    }

    @Test
    fun `collection follows every change to the stored consent without a restart`() {
        val stored = MutableStateFlow(false)
        startGate(stored)

        stored.value = true
        stored.value = false

        assertEquals(listOf(false, true, false), tracker.collectionStates)
    }

    @Test
    fun `an unreadable preferences file reads as denied`() = runTest {
        val unreadable = flow<Boolean> { throw IOException("corrupt") }
        AnalyticsConsentGate(repositoryOver(unreadable), tracker, backgroundScope).start()

        // The read keeps being retried, so the scheduler never goes idle: advance a fixed span
        // rather than running to completion.
        advanceTimeBy(RETRY_SETTLE_MS)

        assertEquals(listOf(false), tracker.collectionStates)
    }

    @Test
    fun `a consent change made after a read failure still reaches the tracker`() = runTest {
        val stored = MutableStateFlow(false)
        var attempts = 0
        val flaky = flow {
            if (attempts++ < 5) throw IOException("corrupt") else emitAll(stored)
        }
        AnalyticsConsentGate(repositoryOver(flaky), tracker, backgroundScope).start()

        advanceTimeBy(RETRY_SETTLE_MS)
        stored.value = true
        advanceTimeBy(RETRY_SETTLE_MS)

        assertEquals(listOf(false, true), tracker.collectionStates)
    }

    @Test
    fun `a throwing tracker does not escape into the application scope`() {
        val throwing = object : AnalyticsTracker by tracker {
            override fun setCollectionEnabled(enabled: Boolean) = throw IllegalStateException()
        }

        val escaped = mutableListOf<Throwable>()

        AnalyticsConsentGate(
            repositoryOver(MutableStateFlow(true)),
            throwing,
            CoroutineScope(UnconfinedTestDispatcher() + CoroutineExceptionHandler { _, e -> escaped += e })
        ).start()

        assertTrue(escaped.isEmpty())
    }

    private companion object {
        const val RETRY_SETTLE_MS = 60_000L
    }
}
