package com.backrecorderapp.ui.privacy

import android.util.Log
import com.backrecorderapp.data.preferences.ConsentRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class PrivacyViewModelTest {

    private val consentRepository = mockk<ConsentRepository>(relaxed = true) {
        every { diagnostics } returns flowOf(false)
        every { marketing } returns flowOf(false)
    }

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>(), any()) } returns 0
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkStatic(Log::class)
    }

    @Test
    fun `the first-launch answer is saved the right way round before moving on`() {
        val viewModel = PrivacyViewModel(consentRepository)
        var moved = false

        viewModel.saveChoices(diagnostics = true, marketing = false) { moved = true }

        coVerify { consentRepository.saveChoices(diagnostics = true, marketing = false) }
        assertTrue(moved)
        assertFalse(viewModel.saveFailed.value)
    }

    @Test
    fun `a failed first-launch save still moves the user on`() {
        coEvery { consentRepository.saveChoices(any(), any()) } throws IOException("disk full")
        val viewModel = PrivacyViewModel(consentRepository)
        var moved = false

        viewModel.saveChoices(diagnostics = true, marketing = false) { moved = true }

        assertTrue(moved)
        assertTrue(viewModel.saveFailed.value)
    }

    @Test
    fun `a failed Settings toggle is reported and cleared by the next successful write`() {
        coEvery { consentRepository.setDiagnostics(true) } throws IOException("disk full")
        val viewModel = PrivacyViewModel(consentRepository)

        viewModel.setDiagnostics(true)
        assertTrue(viewModel.saveFailed.value)

        viewModel.setDiagnostics(false)
        assertFalse(viewModel.saveFailed.value)
    }
}
