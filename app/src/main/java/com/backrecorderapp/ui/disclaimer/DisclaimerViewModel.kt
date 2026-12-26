package com.backrecorderapp.ui.disclaimer

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.ConsentRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.IOException
import javax.inject.Inject

@HiltViewModel
class DisclaimerViewModel @Inject constructor(
    private val appPreferences: AppPreferences,
    consentRepository: ConsentRepository
) : ViewModel() {

    val disclaimerAccepted = appPreferences.disclaimerAccepted
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val privacyChoicesMade = consentRepository.choicesMade
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /**
     * A failed write is survived, not reported: the screen moves on either way, and the
     * disclaimer is asked again on the next launch. An unreadable file leads here (#213), so
     * this write failing is the expected case then.
     */
    fun acceptDisclaimer() {
        viewModelScope.launch {
            try {
                appPreferences.setDisclaimerAccepted(true)
            } catch (e: IOException) {
                Log.e(TAG, "Could not store the disclaimer answer", e)
            }
        }
    }

    private companion object {
        const val TAG = "DisclaimerViewModel"
    }
}
