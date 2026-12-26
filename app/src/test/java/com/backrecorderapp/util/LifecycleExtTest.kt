package com.backrecorderapp.util

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LifecycleExtTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var lifecycle: LifecycleRegistry

    // LifecycleRegistry holds its owner weakly, and stops notifying observers once it is collected.
    private val owner = object : LifecycleOwner {
        override val lifecycle: Lifecycle get() = this@LifecycleExtTest.lifecycle
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        lifecycle = LifecycleRegistry.createUnsafe(owner)
        lifecycle.currentState = Lifecycle.State.CREATED
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun TestScope.move(state: Lifecycle.State) {
        lifecycle.currentState = state
        runCurrent()
    }

    @Test
    fun messageRaisedWhileStoppedIsNotConsumedUntilTheScreenStarts() = runTest(dispatcher) {
        var shown = 0
        var dismissed = false
        val job = launch {
            lifecycle.runOnceWhileStarted {
                shown++
                dismissed = true
            }
        }
        runCurrent()
        assertEquals(0, shown)
        assertFalse(dismissed)

        move(Lifecycle.State.STARTED)
        assertEquals(1, shown)
        assertTrue(dismissed)
        assertTrue(job.isCompleted)
    }

    @Test
    fun stopMidShowCancelsItAndTheNextStartShowsItAgainFromTheTop() = runTest(dispatcher) {
        move(Lifecycle.State.STARTED)
        var attempts = 0
        var dismissed = 0
        val snackbarTimeout = mutableListOf<CompletableDeferred<Unit>>()
        val job = launch {
            lifecycle.runOnceWhileStarted {
                attempts++
                CompletableDeferred<Unit>().also { snackbarTimeout += it }.await()
                dismissed++
            }
        }
        runCurrent()
        assertEquals(1, attempts)

        move(Lifecycle.State.CREATED)
        snackbarTimeout.first().complete(Unit)
        runCurrent()
        assertEquals(0, dismissed)

        move(Lifecycle.State.STARTED)
        assertEquals(2, attempts)
        snackbarTimeout.last().complete(Unit)
        runCurrent()
        assertEquals(1, dismissed)
        assertTrue(job.isCompleted)

        move(Lifecycle.State.CREATED)
        move(Lifecycle.State.STARTED)
        assertEquals(2, attempts)
    }

    @Test
    fun restartBetweenFinishingAndTeardownDoesNotShowItTwice() = runTest(dispatcher) {
        move(Lifecycle.State.STARTED)
        var attempts = 0
        val job = launch {
            lifecycle.runOnceWhileStarted {
                attempts++
                lifecycle.currentState = Lifecycle.State.CREATED
                lifecycle.currentState = Lifecycle.State.STARTED
            }
        }
        runCurrent()

        assertEquals(1, attempts)
        assertTrue(job.isCompleted)
    }

    @Test
    fun destroyedMidShowReturnsWithoutFinishingIt() = runTest(dispatcher) {
        move(Lifecycle.State.STARTED)
        var attempts = 0
        var dismissed = false
        val job = launch {
            lifecycle.runOnceWhileStarted {
                attempts++
                CompletableDeferred<Unit>().await()
                dismissed = true
            }
        }
        runCurrent()

        move(Lifecycle.State.DESTROYED)
        assertEquals(1, attempts)
        assertFalse(dismissed)
        assertTrue(job.isCompleted)
    }

    @Test
    fun destroyedBeforeStartingReturnsWithoutRunning() = runTest(dispatcher) {
        var ran = false
        val job = launch { lifecycle.runOnceWhileStarted { ran = true } }
        runCurrent()

        move(Lifecycle.State.DESTROYED)
        assertFalse(ran)
        assertTrue(job.isCompleted)
    }
}
