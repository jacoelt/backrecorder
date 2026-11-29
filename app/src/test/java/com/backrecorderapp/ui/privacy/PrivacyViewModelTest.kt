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
    fun `allowing diagnostics leaves an untouched marketing switch off`() {
        val viewModel = PrivacyViewModel(consentRepository)
        var moved = false

        viewModel.allowDiagnosticsAndContinue(marketing = false) { moved = true }

        coVerify(exactly = 1) { consentRepository.saveChoices(diagnostics = true, marketing = false) }
        assertTrue(moved)
    }

    @Test
    fun `allowing diagnostics keeps marketing on when the user turned it on`() {
        val viewModel = PrivacyViewModel(consentRepository)

        viewModel.allowDiagnosticsAndContinue(marketing = true) {}

        coVerify(exactly = 1) { consentRepository.saveChoices(diagnostics = true, marketing = true) }
    }

    @Test
    fun `continue with both switches untouched saves both as off`() {
        val viewModel = PrivacyViewModel(consentRepository)

        viewModel.saveChoices(diagnostics = false, marketing = false) {}

        coVerify(exactly = 1) { consentRepository.saveChoices(diagnostics = false, marketing = false) }
    }

    @Test
    fun `a failed allow still moves the user on and reports the failure`() {
        coEvery { consentRepository.saveChoices(any(), any()) } throws IOException("disk full")
        val viewModel = PrivacyViewModel(consentRepository)
        var moved = false

        viewModel.allowDiagnosticsAndContinue(marketing = false) { moved = true }

        assertTrue(moved)
        assertTrue(viewModel.saveFailed.value)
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
