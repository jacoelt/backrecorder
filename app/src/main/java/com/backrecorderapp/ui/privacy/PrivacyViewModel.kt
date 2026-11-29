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

    val marketing: StateFlow<Boolean> =
        consentRepository.marketing.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _saveFailed = MutableStateFlow(false)
    val saveFailed: StateFlow<Boolean> = _saveFailed.asStateFlow()

    /**
     * Records the first-launch answer. [onSaved] runs either way: a write that failed must not
     * hold the user on this screen, and since both choices default to off, the failure leaves
     * nothing collected — only the step, asked again on the next launch.
     */
    fun saveChoices(diagnostics: Boolean, marketing: Boolean, onSaved: () -> Unit) {
        viewModelScope.launch {
            write { consentRepository.saveChoices(diagnostics = diagnostics, marketing = marketing) }
            onSaved()
        }
    }

    /** Diagnostics on, marketing exactly as its switch shows: never switched on as a side effect (#152). */
    fun allowDiagnosticsAndContinue(marketing: Boolean, onSaved: () -> Unit) =
        saveChoices(diagnostics = true, marketing = marketing, onSaved = onSaved)

    fun setDiagnostics(consent: Boolean) {
        viewModelScope.launch { write { consentRepository.setDiagnostics(consent) } }
    }

    fun setMarketing(consent: Boolean) {
        viewModelScope.launch { write { consentRepository.setMarketing(consent) } }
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
