package com.backrecorderapp.ui.privacy

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.backrecorderapp.data.preferences.ConsentRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class PrivacyAnswer { ALLOW_DIAGNOSTICS, AS_SHOWN }

/** Backs both the first-launch privacy step and the Privacy section of Settings (#129). */
@HiltViewModel
class PrivacyViewModel @Inject constructor(
    private val consentRepository: ConsentRepository
) : ViewModel() {

    private companion object {
        const val TAG = "PrivacyViewModel"
    }

    val diagnostics: StateFlow<Boolean> =
        consentRepository.diagnostics.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _saveFailed = MutableStateFlow(false)
    val saveFailed: StateFlow<Boolean> = _saveFailed.asStateFlow()

    // Held here rather than in the composition (#160): a rotation mid-save re-enabled both buttons
    // and a second tap saved the answer twice.
    private val _answering = MutableStateFlow<PrivacyAnswer?>(null)
    val answering: StateFlow<PrivacyAnswer?> = _answering.asStateFlow()

    // The screen navigates when this turns true rather than through a callback captured at the
    // tap, which a recreated activity's navigation would no longer own.
    private val _answered = MutableStateFlow(false)
    val answered: StateFlow<Boolean> = _answered.asStateFlow()

    /** Diagnostics exactly as its switch shows. */
    fun saveChoices(diagnostics: Boolean) = answer(PrivacyAnswer.AS_SHOWN, diagnostics)

    fun allowDiagnosticsAndContinue() = answer(PrivacyAnswer.ALLOW_DIAGNOSTICS, diagnostics = true)

    /**
     * Records the first-launch answer, once. The step is left either way: a write that failed must
     * not hold the user on this screen, and since the choice defaults to off, the failure leaves
     * nothing collected — only the step, asked again on the next launch.
     */
    private fun answer(choice: PrivacyAnswer, diagnostics: Boolean) {
        if (_answering.value != null) return
        _answering.value = choice
        viewModelScope.launch {
            write { consentRepository.saveChoices(diagnostics) }
            _answered.value = true
        }
    }

    fun setDiagnostics(consent: Boolean) {
        viewModelScope.launch { write { consentRepository.setDiagnostics(consent) } }
    }

    // An unguarded DataStore write in a view model is how #97 crashed Settings.
    private suspend fun write(block: suspend () -> Unit) {
        try {
            block()
            _saveFailed.value = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not save privacy choice", e)
            _saveFailed.value = true
        }
    }
}
