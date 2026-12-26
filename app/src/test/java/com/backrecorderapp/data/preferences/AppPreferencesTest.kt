package com.backrecorderapp.data.preferences

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import app.cash.turbine.test
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/** What each preference answers when its file cannot be read (#213). */
@OptIn(ExperimentalCoroutinesApi::class)
class AppPreferencesTest {

    private val tipDue = preferencesOf(stringPreferencesKey("keep_alive_tip") to "due")

    @Before
    fun setup() {
        mockkStatic(Log::class)
        every { Log.e(any(), any(), any()) } returns 0
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    private fun preferencesOver(data: Flow<Preferences>) = AppPreferences(
        object : DataStore<Preferences> {
            override val data = data
            override suspend fun updateData(
                transform: suspend (Preferences) -> Preferences
            ): Preferences = throw IOException("read-only")
        }
    )

    private fun unreadable() = preferencesOver(flow { throw IOException("corrupt") })

    @Test
    fun `an unreadable file hides the keep-alive tip`() = runTest {
        assertEquals(false, unreadable().keepAliveTipVisible.first())
    }

    @Test
    fun `an unreadable file asks for the first-launch steps again`() = runTest {
        assertEquals(false, unreadable().disclaimerAccepted.first())
        assertEquals(false, unreadable().privacyChoicesMade.first())
    }

    @Test
    fun `an unreadable file reads as uploads off`() = runTest {
        assertEquals(CloudUploadMode.OFF, unreadable().cloudUploadMode.first())
    }

    @Test
    fun `an unreadable file does not reconnect a Drive account the user may have removed`() =
        runTest {
            assertEquals(true, unreadable().driveDisconnected.first())
        }

    /** The boot receiver blocks the main thread on this read, so it cannot wait out a retry. */
    @Test
    fun `an unreadable file answers the boot receiver without waiting`() = runTest {
        assertEquals(false, unreadable().wasRecordingBeforeShutdown.first())
        assertEquals(0L, currentTime)
    }

    /** Null would let the next grant pin whichever account Google considers current. */
    @Test
    fun `an unreadable Drive account is an error rather than no account`() = runTest {
        val thrown = runCatching { unreadable().driveAccountId.first() }.exceptionOrNull()

        assertTrue(thrown is IOException)
    }

    @Test
    fun `a failure that is not a read failure is not hidden behind a fallback`() = runTest {
        val broken = preferencesOver(flow { throw IllegalStateException("bug") })

        listOf(broken.keepAliveTipVisible, broken.wasRecordingBeforeShutdown).forEach {
            val thrown = runCatching { it.first() }.exceptionOrNull()
            assertTrue("was $thrown", thrown is IllegalStateException)
        }
    }

    @Test
    fun `the stored value is read once the file recovers`() = runTest {
        var failuresLeft = 6
        val recovering = flow {
            if (failuresLeft-- > 0) throw IOException("unreadable")
            emitAll(flowOf(tipDue))
        }

        preferencesOver(recovering).keepAliveTipVisible.test {
            assertEquals(false, awaitItem())
            assertEquals(true, awaitItem())
            awaitComplete()
        }
    }

    /** Falling back here would throw a user who is already past the disclaimer back onto it. */
    @Test
    fun `a failure after a successful read keeps the value already read`() = runTest {
        val accepted = preferencesOf(booleanPreferencesKey("disclaimer_accepted") to true)
        var reads = 0
        val failsAfterFirstRead = flow {
            if (reads++ == 0) emit(accepted)
            throw IOException("unreadable")
        }

        preferencesOver(failsAfterFirstRead).disclaimerAccepted.test {
            assertEquals(true, awaitItem())
            advanceTimeBy(60_000)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
        assertTrue("retried past the fallback", reads > 4)
    }

    @Test
    fun `a readable file is reported as stored`() = runTest {
        assertEquals(true, preferencesOver(flowOf(tipDue)).keepAliveTipVisible.first())
        assertEquals(false, preferencesOver(flowOf(emptyPreferences())).driveDisconnected.first())
    }
}
