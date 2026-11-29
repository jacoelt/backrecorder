package com.backrecorderapp.ui.privacy

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.backrecorderapp.R
import com.backrecorderapp.ui.components.BusyButton

@Composable
fun PrivacyConsentScreen(
    onDone: () -> Unit,
    viewModel: PrivacyViewModel = hiltViewModel()
) {
    // Local until Continue: the step is answered as a pair, and a rotation must not reset a switch.
    var diagnostics by rememberSaveable { mutableStateOf(false) }
    var marketing by rememberSaveable { mutableStateOf(false) }
    // Not saveable: the save and the navigation it ends in belong to the composition that tapped,
    // so a recreated screen restoring a non-null answer would hold both buttons disabled for good.
    var saving by remember { mutableStateOf<PrivacyAnswer?>(null) }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(24.dp)
        ) {
            Text(
                text = stringResource(R.string.privacy_title),
                style = MaterialTheme.typography.headlineMedium
            )
            Spacer(modifier = Modifier.height(16.dp))

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = stringResource(R.string.privacy_intro),
                    style = MaterialTheme.typography.bodyLarge
                )
                Spacer(modifier = Modifier.height(16.dp))
                PrivacyChoiceRow(
                    title = stringResource(R.string.privacy_diagnostics),
                    description = stringResource(R.string.privacy_diagnostics_desc),
                    checked = diagnostics,
                    onCheckedChange = { diagnostics = it },
                    recommended = true
                )
                PrivacyChoiceRow(
                    title = stringResource(R.string.privacy_marketing),
                    description = stringResource(R.string.privacy_marketing_desc),
                    checked = marketing,
                    onCheckedChange = { marketing = it }
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = stringResource(R.string.privacy_change_later),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            val savingDescription = stringResource(R.string.privacy_saving)
            // Primary and secondary as #152 specifies, but the same size and width, the switches
            // still off and declining still one tap: that parity is what keeps the consent valid
            // under GDPR, so Continue must not be demoted further.
            BusyButton(
                busy = saving == PrivacyAnswer.ALLOW_DIAGNOSTICS,
                enabled = saving == null,
                text = stringResource(R.string.privacy_allow_diagnostics_continue),
                busyStateDescription = savingDescription,
                onClick = {
                    saving = PrivacyAnswer.ALLOW_DIAGNOSTICS
                    viewModel.allowDiagnosticsAndContinue(marketing, onSaved = onDone)
                },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            BusyButton(
                busy = saving == PrivacyAnswer.AS_SHOWN,
                enabled = saving == null,
                text = stringResource(R.string.privacy_continue),
                busyStateDescription = savingDescription,
                onClick = {
                    saving = PrivacyAnswer.AS_SHOWN
                    viewModel.saveChoices(diagnostics, marketing, onSaved = onDone)
                },
                modifier = Modifier.fillMaxWidth(),
                outlined = true
            )
        }
    }
}

private enum class PrivacyAnswer { ALLOW_DIAGNOSTICS, AS_SHOWN }

@Composable
fun PrivacyChoiceRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    recommended: Boolean = false
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            if (recommended) RecommendedLabel()
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            modifier = Modifier.padding(start = 16.dp)
        )
    }
}

@Composable
private fun RecommendedLabel() {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.padding(vertical = 4.dp)
    ) {
        Text(
            text = stringResource(R.string.privacy_recommended),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
        )
    }
}
