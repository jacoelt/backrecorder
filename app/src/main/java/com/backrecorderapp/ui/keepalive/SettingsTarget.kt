package com.backrecorderapp.ui.keepalive

import android.provider.Settings

/** A system or vendor settings screen, kept free of `Intent` so the fallback chain runs on the JVM. */
sealed interface SettingsTarget {
    data class Component(val packageName: String, val className: String) : SettingsTarget
    data class Action(val action: String) : SettingsTarget
    data object AppDetails : SettingsTarget

    companion object {
        /**
         * The list, not `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`: the direct exemption dialog
         * needs `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, which Play restricts to a short list of
         * use cases and reviews per app. A recorder already running a microphone foreground
         * service is not clearly on it, and a rejection would block a release, so the user is
         * sent to the screen instead - it costs one extra tap and needs no permission.
         */
        val BatteryOptimizationList = Action(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        val SystemSettings = Action(Settings.ACTION_SETTINGS)
    }
}

/**
 * Opens the first of [candidates] that works, then the app's own details page, then the settings
 * app itself - so a tap always lands somewhere, and never on a crash.
 *
 * Only [SettingsTarget.Component]s are checked with [canResolve]: those are the undocumented vendor
 * screens declared under `<queries>`. Settings actions are not, because package visibility can make
 * `resolveActivity` answer null for an implicit intent the platform would deliver; for those the
 * launch itself is the check, and [launch] must report an `ActivityNotFoundException` or a
 * `SecurityException` (an unexported vendor activity resolves but refuses) as false.
 */
fun openFirstAvailable(
    candidates: List<SettingsTarget>,
    canResolve: (SettingsTarget.Component) -> Boolean,
    launch: (SettingsTarget) -> Boolean
): SettingsTarget? =
    (candidates + SettingsTarget.AppDetails + SettingsTarget.SystemSettings)
        .distinct()
        .asSequence()
        .filter { it !is SettingsTarget.Component || canResolve(it) }
        .firstOrNull { launch(it) }
