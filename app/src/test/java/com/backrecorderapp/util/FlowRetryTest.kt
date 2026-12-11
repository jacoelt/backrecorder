package com.backrecorderapp.util

import app.cash.turbine.test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class FlowRetryTest {

    @Test
    fun `a value published after a persistent failure still reaches the collector`() = runTest {
        val upstream = MutableStateFlow("first")
        var failures = 0
        val flaky = flow {
            if (failures++ < 5) throw IOException("unreadable")
            emitAll(upstream)
        }

        flaky.retryIndefinitely(onPersistentFailure = { emit("fallback") }).test {
            assertEquals("fallback", awaitItem())
            assertEquals("first", awaitItem())

            upstream.value = "second"

            assertEquals("second", awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the fallback runs once per collection, not once per failure`() = runTest {
        val upstream = MutableStateFlow("value")
        val fallbacks = mutableListOf<Throwable>()
        var attempts = 0
        val flaky = flow {
            attempts++
            when {
                attempts <= 4 -> throw IOException("unreadable")
                attempts == 5 -> {
                    emit("recovered")
                    throw IOException("unreadable again")
                }
                attempts <= 8 -> throw IOException("unreadable again")
                else -> emitAll(upstream)
            }
        }

        flaky.retryIndefinitely(onPersistentFailure = { fallbacks += it }).test {
            assertEquals("recovered", awaitItem())
            assertEquals("value", awaitItem())
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(1, fallbacks.size)
    }

    @Test
    fun `an upstream that emits before failing still reaches the fallback`() = runTest {
        val fallbacks = mutableListOf<Throwable>()
        val emitThenFail = flow {
            emit("cached")
            throw IOException("unreadable")
        }

        val collection = backgroundScope.launch {
            emitThenFail.retryIndefinitely(onPersistentFailure = { fallbacks += it }).collect {}
        }
        advanceTimeBy(SETTLE_MS)
        collection.cancel()

        assertEquals(1, fallbacks.size)
    }

    @Test
    fun `a failure the caller does not accept is rethrown`() = runTest {
        val thrown = runCatching {
            flow<String> { throw IllegalStateException("bug") }
                .retryIndefinitely(retryable = { it is IOException })
                .collect {}
        }.exceptionOrNull()

        assertTrue(thrown is IllegalStateException)
    }

    @Test
    fun `the backoff grows and then stops at the cap`() {
        assertEquals(1_000L, retryDelayMs(0))
        assertEquals(2_000L, retryDelayMs(1))
        assertEquals(8_000L, retryDelayMs(3))
        assertEquals(60_000L, retryDelayMs(6))
        assertEquals(60_000L, retryDelayMs(Long.MAX_VALUE))
    }

    private companion object {
        const val SETTLE_MS = 60_000L
    }
}
