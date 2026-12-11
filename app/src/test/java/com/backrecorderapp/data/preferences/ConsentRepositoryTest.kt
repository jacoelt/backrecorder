package com.backrecorderapp.data.preferences

import android.util.Log
import app.cash.turbine.test
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ConsentRepositoryTest {

    @Before
    fun setup() {
        mockkStatic(Log::class)
        every { Log.e(any(), any(), any()) } returns 0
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

    @Test
    fun `a persistent read failure reads as denied`() = runTest {
        repositoryOver(flow { throw IOException("corrupt") }).diagnostics.test {
            assertEquals(false, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a consent change made after a read failure still takes effect`() = runTest {
        val stored = MutableStateFlow(false)
        var attempts = 0
        val flaky = flow {
            if (attempts++ < 5) throw IOException("corrupt")
            emitAll(stored)
        }

        repositoryOver(flaky).diagnostics.test {
            assertEquals(false, awaitItem())

            stored.value = true

            assertEquals(true, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a failure that is not a read failure is not treated as denied`() = runTest {
        val thrown = runCatching {
            repositoryOver(flow { throw IllegalStateException("bug") }).diagnostics.collect {}
        }.exceptionOrNull()

        assertTrue(thrown is IllegalStateException)
    }
}
