package com.backrecorderapp.ui.keepalive

import androidx.annotation.StringRes
import com.backrecorderapp.R
import java.util.Locale

/**
 * The manufacturer families whose background-app killing needs its own instructions (#161).
 *
 * The steps are bundled rather than fetched from dontkillmyapp.com's API: they ship reviewed and
 * versioned with the app, work offline, and are our own wording - the site is linked, not copied.
 *
 * [settingsTargets] name vendor activities that are undocumented and move between OS versions, so
 * each is only a candidate: [openFirstAvailable] skips any that does not resolve or refuses to
 * launch, and every package here must also be listed under `<queries>` in the manifest, or
 * package visibility hides it from `resolveActivity` on Android 11+.
 */
enum class DeviceVendor(
    @StringRes val displayName: Int,
    val steps: List<Int>,
    val settingsTargets: List<SettingsTarget>,
    val dontKillMyAppPath: String
) {
    XIAOMI(
        R.string.keep_alive_vendor_xiaomi,
        listOf(
            R.string.keep_alive_xiaomi_step_autostart,
            R.string.keep_alive_xiaomi_step_battery,
            R.string.keep_alive_step_lock_recents
        ),
        listOf(
            SettingsTarget.Component(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            )
        ),
        "xiaomi"
    ),
    SAMSUNG(
        R.string.keep_alive_vendor_samsung,
        listOf(
            R.string.keep_alive_samsung_step_never_sleeping,
            R.string.keep_alive_samsung_step_unused_apps,
            R.string.keep_alive_samsung_step_unrestricted
        ),
        listOf(
            SettingsTarget.Component(
                "com.samsung.android.lool",
                "com.samsung.android.sm.battery.ui.BatteryActivity"
            ),
            SettingsTarget.Component(
                "com.samsung.android.lool",
                "com.samsung.android.sm.ui.battery.BatteryActivity"
            )
        ),
        "samsung"
    ),
    HUAWEI(
        R.string.keep_alive_vendor_huawei,
        listOf(
            R.string.keep_alive_huawei_step_app_launch,
            R.string.keep_alive_step_lock_recents,
            R.string.keep_alive_huawei_step_power_monitor
        ),
        listOf(
            SettingsTarget.Component(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
            ),
            SettingsTarget.Component(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.optimize.process.ProtectActivity"
            ),
            SettingsTarget.Component(
                "com.hihonor.systemmanager",
                "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
            )
        ),
        "huawei"
    ),
    ONEPLUS(
        R.string.keep_alive_vendor_oneplus,
        listOf(
            R.string.keep_alive_oneplus_step_battery,
            R.string.keep_alive_oneplus_step_background,
            R.string.keep_alive_step_lock_recents
        ),
        listOf(
            SettingsTarget.Component(
                "com.oneplus.security",
                "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"
            )
        ),
        "oneplus"
    ),
    OPPO(
        R.string.keep_alive_vendor_oppo,
        listOf(
            R.string.keep_alive_oppo_step_background,
            R.string.keep_alive_oppo_step_auto_launch,
            R.string.keep_alive_step_lock_recents
        ),
        listOf(
            SettingsTarget.Component(
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity"
            ),
            SettingsTarget.Component(
                "com.coloros.safecenter",
                "com.coloros.safecenter.startupapp.StartupAppListActivity"
            ),
            SettingsTarget.Component(
                "com.oppo.safe",
                "com.oppo.safe.permission.startup.StartupAppListActivity"
            )
        ),
        "oppo"
    ),
    VIVO(
        R.string.keep_alive_vendor_vivo,
        listOf(
            R.string.keep_alive_vivo_step_background_power,
            R.string.keep_alive_vivo_step_autostart,
            R.string.keep_alive_step_lock_recents
        ),
        listOf(
            SettingsTarget.Component(
                "com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
            ),
            SettingsTarget.Component(
                "com.iqoo.secure",
                "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"
            )
        ),
        "vivo"
    ),
    GENERIC(
        R.string.keep_alive_vendor_generic,
        listOf(
            R.string.keep_alive_generic_step_unrestricted,
            R.string.keep_alive_generic_step_vendor_lists,
            R.string.keep_alive_generic_step_cleaners
        ),
        emptyList(),
        ""
    );

    val dontKillMyAppUrl: String get() = "https://dontkillmyapp.com/$dontKillMyAppPath"

    companion object {
        private val byName = mapOf(
            "xiaomi" to XIAOMI, "redmi" to XIAOMI, "poco" to XIAOMI,
            "samsung" to SAMSUNG,
            "huawei" to HUAWEI, "honor" to HUAWEI,
            "oneplus" to ONEPLUS,
            "oppo" to OPPO, "realme" to OPPO,
            "vivo" to VIVO, "iqoo" to VIVO
        )

        /**
         * Brand is consulted after manufacturer because sub-brands are not consistent about which
         * of the two carries their name (a POCO reports manufacturer Xiaomi, an Honor may report
         * either). `Locale.ROOT`, since a Turkish default locale lowercases `I` to a dotless `ı`.
         */
        fun from(manufacturer: String?, brand: String?): DeviceVendor =
            sequenceOf(manufacturer, brand)
                .mapNotNull { it?.trim()?.lowercase(Locale.ROOT) }
                .firstNotNullOfOrNull { byName[it] }
                ?: GENERIC
    }
}
