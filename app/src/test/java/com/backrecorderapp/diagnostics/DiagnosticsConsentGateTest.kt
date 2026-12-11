package com.backrecorderapp.diagnostics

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
class DiagnosticsConsentGateTest {

    private val reporter = FakeCrashReporter()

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

    private fun repositoryOver(diagnostics: Flow<Boolean>): ConsentRepository {
        val preferences = mockk<AppPreferences>(relaxed = true)
        every { preferences.diagnosticsConsent } returns diagnostics
        return ConsentRepository(preferences)
    }

    private fun startGate(diagnostics: Flow<Boolean>) =
        DiagnosticsConsentGate(
            repositoryOver(diagnostics),
            reporter,
            CoroutineScope(UnconfinedTestDispatcher())
        ).start()

    @Test
    fun `collection stays off when consent was never given`() {
        startGate(MutableStateFlow(false))

        assertEquals(listOf(false), reporter.collectionStates)
    }

    @Test
    fun `collection follows every change to the stored consent without a restart`() {
        val stored = MutableStateFlow(false)
        startGate(stored)

        stored.value = true
        stored.value = false

        assertEquals(listOf(false, true, false), reporter.collectionStates)
    }

    @Test
    fun `stored consent turns collection on at launch`() {
        startGate(MutableStateFlow(true))

        assertEquals(listOf(true), reporter.collectionStates)
    }

    @Test
    fun `an unreadable preferences file reads as denied rather than crashing`() = runTest {
        val unreadable = flow<Boolean> { throw IOException("corrupt") }
        DiagnosticsConsentGate(repositoryOver(unreadable), reporter, backgroundScope).start()

        // The read keeps being retried, so the scheduler never goes idle: advance a fixed span
        // rather than running to completion.
        advanceTimeBy(RETRY_SETTLE_MS)

        assertEquals(listOf(false), reporter.collectionStates)
    }

    @Test
    fun `a throwing reporter does not escape into the application scope`() {
        val throwing = object : CrashReporter by reporter {
            override fun setCollectionEnabled(enabled: Boolean) = throw IllegalStateException()
        }

        val escaped = mutableListOf<Throwable>()

        DiagnosticsConsentGate(
            repositoryOver(MutableStateFlow(true)),
            throwing,
            CoroutineScope(
                UnconfinedTestDispatcher() + CoroutineExceptionHandler { _, e -> escaped += e }
            )
        ).start()

        assertTrue(escaped.isEmpty())
    }

    private companion object {
        const val RETRY_SETTLE_MS = 60_000L
    }
}
