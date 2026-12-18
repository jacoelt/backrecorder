package com.backrecorderapp.ui.privacy

import android.util.Log
import com.backrecorderapp.data.preferences.ConsentRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class PrivacyViewModelTest {

    private val consentRepository = mockk<ConsentRepository>(relaxed = true) {
        every { diagnostics } returns flowOf(false)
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
    fun `continue saves diagnostics as its switch shows, then moves on`() {
        val viewModel = PrivacyViewModel(consentRepository)

        viewModel.saveChoices(diagnostics = true)

        coVerify(exactly = 1) { consentRepository.saveChoices(true) }
        assertTrue(viewModel.answered.value)
        assertFalse(viewModel.saveFailed.value)
    }

    @Test
    fun `continue with the switch untouched saves diagnostics off`() {
        val viewModel = PrivacyViewModel(consentRepository)

        viewModel.saveChoices(diagnostics = false)

        coVerify(exactly = 1) { consentRepository.saveChoices(false) }
        assertTrue(viewModel.answered.value)
    }

    @Test
    fun `allowing diagnostics saves it on whatever the switch shows`() {
        val viewModel = PrivacyViewModel(consentRepository)

        viewModel.allowDiagnosticsAndContinue()

        coVerify(exactly = 1) { consentRepository.saveChoices(true) }
        assertTrue(viewModel.answered.value)
    }

    @Test
    fun `a second answer while the first is saving is ignored (issue 160)`() {
        val write = CompletableDeferred<Unit>()
        coEvery { consentRepository.saveChoices(any()) } coAnswers { write.await() }
        val viewModel = PrivacyViewModel(consentRepository)

        viewModel.allowDiagnosticsAndContinue()
        assertEquals(PrivacyAnswer.ALLOW_DIAGNOSTICS, viewModel.answering.value)
        assertFalse(viewModel.answered.value)

        viewModel.saveChoices(diagnostics = false)
        viewModel.allowDiagnosticsAndContinue()
        write.complete(Unit)

        coVerify(exactly = 1) { consentRepository.saveChoices(any()) }
        coVerify(exactly = 1) { consentRepository.saveChoices(true) }
        assertEquals(PrivacyAnswer.ALLOW_DIAGNOSTICS, viewModel.answering.value)
        assertTrue(viewModel.answered.value)
    }

    @Test
    fun `nothing is being answered before a tap`() {
        val viewModel = PrivacyViewModel(consentRepository)

        assertNull(viewModel.answering.value)
        assertFalse(viewModel.answered.value)
    }

    @Test
    fun `a failed allow still moves the user on and reports the failure`() {
        coEvery { consentRepository.saveChoices(any()) } throws IOException("disk full")
        val viewModel = PrivacyViewModel(consentRepository)

        viewModel.allowDiagnosticsAndContinue()

        assertTrue(viewModel.answered.value)
        assertTrue(viewModel.saveFailed.value)
    }

    @Test
    fun `a failed first-launch save still moves the user on`() {
        coEvery { consentRepository.saveChoices(any()) } throws IOException("disk full")
        val viewModel = PrivacyViewModel(consentRepository)

        viewModel.saveChoices(diagnostics = true)

        assertTrue(viewModel.answered.value)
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
