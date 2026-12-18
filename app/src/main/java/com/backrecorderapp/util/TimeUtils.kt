package com.backrecorderapp.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object TimeUtils {

    private val TIME_FORMAT = SimpleDateFormat("HH:mm", Locale.US)
    private val DATETIME_FORMAT = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)

    fun formatTime(epochMs: Long): String = TIME_FORMAT.format(Date(epochMs))

    /** "Mon 18:30", in the user's locale: for moments that may not be today. */
    fun formatDayAndTime(epochMs: Long): String =
        SimpleDateFormat("EEE HH:mm", Locale.getDefault()).format(Date(epochMs))

    /** Whole hours from [now] to [epochMs], rounded up, so "in 12 h" is never an hour early. */
    fun hoursUntil(epochMs: Long, now: Long): Int =
        ((epochMs - now + HOUR_MS - 1) / HOUR_MS).coerceAtLeast(0).toInt()

    /** Calendar days between [epochMs] and [now] in the default zone: 0 today, 1 yesterday. */
    fun daysAgo(epochMs: Long, now: Long): Int {
        val zone = java.time.ZoneId.systemDefault()
        val day = java.time.Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return java.time.temporal.ChronoUnit.DAYS.between(day, today).toInt()
    }

    /** "3h 24m", or "24m" under an hour: a span's length, where seconds are noise. */
    fun compactDuration(durationMs: Long): String {
        val totalMinutes = durationMs / 60_000
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return if (hours > 0) "${hours}h ${minutes}m" else "${minutes}m"
    }

    private const val HOUR_MS = 60 * 60 * 1000L

    fun formatForFilename(epochMs: Long): String = DATETIME_FORMAT.format(Date(epochMs))

    fun durationString(durationMs: Long): String {
        val seconds = (durationMs / 1000) % 60
        val minutes = (durationMs / (1000 * 60)) % 60
        val hours = durationMs / (1000 * 60 * 60)
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }
}
