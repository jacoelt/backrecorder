package com.backrecorderapp.analytics

import com.backrecorderapp.data.billing.BillingPeriod
import com.backrecorderapp.data.preferences.CloudUploadMode

/**
 * Every event, parameter and user property the app sends (#130), named here and nowhere else.
 *
 * Values are coarse by rule: a flag, a bucket or a setting, never a recording name, URI, path,
 * account, exact duration or timestamp. A purchase has no event of its own on purpose: once
 * Firebase is linked to Play it collects `in_app_purchase` itself, trials included, and a manual
 * copy would be counted twice by Google Ads.
 */
sealed interface AnalyticsEvent {
    val name: String
    val params: Map<String, String>

    data class RecordingStarted(val first: Boolean) : AnalyticsEvent {
        override val name get() = "recording_started"
        override val params get() = mapOf(Param.FIRST to first.toString())
    }

    data class RecordingSaved(
        val first: Boolean,
        val duration: DurationBucket,
        val network: NetworkType
    ) : AnalyticsEvent {
        override val name get() = "recording_saved"
        override val params
            get() = mapOf(
                Param.FIRST to first.toString(),
                Param.DURATION_BUCKET to duration.value,
                Param.NETWORK to network.value
            )
    }

    data class DriveConnected(val first: Boolean) : AnalyticsEvent {
        override val name get() = "drive_connected"
        override val params get() = mapOf(Param.FIRST to first.toString())
    }

    data class UploadModeChanged(val mode: CloudUploadMode) : AnalyticsEvent {
        override val name get() = "upload_mode_changed"
        override val params get() = mapOf(Param.MODE to mode.analyticsValue)
    }

    /** Firebase's recommended name, so Google Ads reads it as a checkout without mapping. */
    data class BeginCheckout(val plan: BillingPeriod, val trial: Boolean) : AnalyticsEvent {
        override val name get() = "begin_checkout"
        override val params
            get() = mapOf(Param.PLAN to plan.basePlanId, Param.TRIAL to trial.toString())
    }

    object Param {
        const val FIRST = "first"
        const val DURATION_BUCKET = "duration_bucket"
        const val NETWORK = "network"
        const val MODE = "mode"
        const val PLAN = "plan"
        const val TRIAL = "trial"
    }
}

enum class UserProperty(val key: String) {
    UPLOAD_MODE("upload_mode"),
    PREMIUM("premium"),
    DRIVE_CONNECTED("drive_connected")
}

enum class DurationBucket(val value: String) {
    UNDER_5_MIN("<5m"),
    FROM_5_TO_30_MIN("5-30m"),
    FROM_30_MIN_TO_2_H("30m-2h"),
    OVER_2_H(">2h");

    companion object {
        private const val MINUTE_MS = 60_000L

        fun of(durationMs: Long): DurationBucket = when {
            durationMs < 5 * MINUTE_MS -> UNDER_5_MIN
            durationMs < 30 * MINUTE_MS -> FROM_5_TO_30_MIN
            durationMs <= 120 * MINUTE_MS -> FROM_30_MIN_TO_2_H
            else -> OVER_2_H
        }
    }
}

enum class NetworkType(val value: String) {
    WIFI("wifi"),
    CELLULAR("cellular"),

    /** Connected over neither Wi-Fi nor cellular (ethernet, say); beyond the issue's three values. */
    OTHER("other"),
    NONE("none")
}

val CloudUploadMode.analyticsValue: String get() = name.lowercase()
