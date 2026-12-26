package com.backrecorderapp.ui.disclaimer

import android.util.Log
import com.backrecorderapp.data.preferences.AppPreferences
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class DisclaimerViewModelTest {

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkStatic(Log::class)
        every { Log.e(any(), any(), any()) } returns 0
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        Dispatchers.resetMain()
    }

    /** `runTest` rethrows an exception that escaped `viewModelScope`, which is the crash. */
    @Test
    fun `accepting the disclaimer survives a failed write`() = runTest {
        val preferences = mockk<AppPreferences>(relaxed = true)
        coEvery { preferences.setDisclaimerAccepted(true) } throws IOException("read-only")

        DisclaimerViewModel(preferences, mockk(relaxed = true)).acceptDisclaimer()

        coVerify { preferences.setDisclaimerAccepted(true) }
    }
}
