package com.backrecorderapp.ui.keepalive

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.backrecorderapp.R

private const val TAG = "KeepAlive"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KeepAliveScreen(onNavigateBack: () -> Unit) {
    val context = LocalContext.current
    val vendor = remember { DeviceVendor.from(Build.MANUFACTURER, Build.BRAND) }
    var exempt by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }

    // Re-read on every resume: the user changes this on a system screen and comes back here.
    LifecycleResumeEffect(Unit) {
        exempt = isIgnoringBatteryOptimizations(context)
        onPauseOrDispose { }
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.keep_alive_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back)
                        )
                    }
                },
                windowInsets = WindowInsets.safeDrawing
                    .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            Text(
                text = stringResource(R.string.keep_alive_intro),
                style = MaterialTheme.typography.bodyMedium
            )

            Spacer(modifier = Modifier.height(24.dp))
            Text(
                text = stringResource(R.string.keep_alive_battery_heading),
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(modifier = Modifier.height(8.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (exempt) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)
                    } else {
                        MaterialTheme.colorScheme.error.copy(alpha = 0.1f)
                    }
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(
                            if (exempt) {
                                R.string.keep_alive_battery_exempt
                            } else {
                                R.string.keep_alive_battery_optimized
                            }
                        ),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.keep_alive_battery_how),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = {
                            openSettings(context, listOf(SettingsTarget.BatteryOptimizationList))
                        }
                    ) {
                        Text(stringResource(R.string.keep_alive_battery_open))
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = stringResource(
                    R.string.keep_alive_vendor_heading,
                    stringResource(vendor.displayName)
                ),
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.keep_alive_vendor_manual),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            vendor.steps.forEachIndexed { index, step ->
                Row(modifier = Modifier.padding(vertical = 4.dp)) {
                    Text(
                        text = "${index + 1}.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(step),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(onClick = { openSettings(context, vendor.settingsTargets) }) {
                Text(
                    stringResource(
                        if (vendor.settingsTargets.isEmpty()) {
                            R.string.keep_alive_open_app_settings
                        } else {
                            R.string.keep_alive_open_vendor_settings
                        }
                    )
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            TextButton(onClick = { openUrl(context, vendor.dontKillMyAppUrl) }) {
                Text(stringResource(R.string.keep_alive_more_detail))
            }
        }
    }
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val powerManager = context.getSystemService(PowerManager::class.java) ?: return false
    return powerManager.isIgnoringBatteryOptimizations(context.packageName)
}

private fun openSettings(context: Context, candidates: List<SettingsTarget>) {
    val opened = openFirstAvailable(
        candidates,
        canResolve = { isSystemActivity(context, it.toIntent(context)) },
        launch = { target -> tryStart(context, target.toIntent(context)) }
    )
    if (opened == null) Log.w(TAG, "No settings screen could be opened")
}

/**
 * Several vendor packages are absent on most phones of that vendor, so a sideloaded app could
 * claim the name; the guide must not present its screen as the system settings it points users to.
 */
private fun isSystemActivity(context: Context, intent: Intent): Boolean {
    val app = context.packageManager.resolveActivity(intent, 0)?.activityInfo?.applicationInfo
    return app != null && (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
}

private fun openUrl(context: Context, url: String) {
    tryStart(context, Intent(Intent.ACTION_VIEW, Uri.parse(url)))
}

private fun tryStart(context: Context, intent: Intent): Boolean = try {
    context.startActivity(intent)
    true
} catch (e: ActivityNotFoundException) {
    false
} catch (e: SecurityException) {
    false
}

private fun SettingsTarget.toIntent(context: Context): Intent = when (this) {
    is SettingsTarget.Component -> Intent().setComponent(ComponentName(packageName, className))
    is SettingsTarget.Action -> Intent(action)
    SettingsTarget.AppDetails -> Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null)
    )
}
