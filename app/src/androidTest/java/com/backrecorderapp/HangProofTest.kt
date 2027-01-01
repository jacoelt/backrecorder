package com.backrecorderapp

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith

/** TEMPORARY: proves the hang watchdog in CI. Removed before merge. */
@RunWith(AndroidJUnit4::class)
class HangProofTest {

    @get:Rule
    val stuckRule = object : TestWatcher() {
        override fun starting(description: Description) {
            if (description.methodName == "hangsInARule") runBlocking { awaitCancellation() }
        }
    }

    @Test
    fun hangsInARule() = Unit

    @Test
    fun hangsOnTheMainThread() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { Thread.sleep(Long.MAX_VALUE) }
    }
}
