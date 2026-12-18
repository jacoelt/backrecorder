package com.backrecorderapp.retention

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import com.backrecorderapp.BackRecorderApp
import com.backrecorderapp.R
import com.backrecorderapp.notification.ACTION_SELECT_EXPIRING_AUDIO
import com.backrecorderapp.notification.mainActivityPendingIntent
import com.backrecorderapp.util.TimeUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** A seam for the reason `UploadFailureNotifier` is one: `NotificationCompat.build()` throws on the JVM. */
interface ExpiryWarningNotifier {
    fun notifyAudioExpiring(stoppedAt: Long, deletionAt: Long)
}

class SystemExpiryWarningNotifier @Inject constructor(
    @ApplicationContext private val context: Context
) : ExpiryWarningNotifier {

    private companion object {
        /** Clear of the service (1, 2), the recovery notice (100), the save failure (200) and uploads (1000+). */
        const val NOTIFICATION_ID = 300
        const val REQUEST_CODE = 300
    }

    override fun notifyAudioExpiring(stoppedAt: Long, deletionAt: Long) {
        val intent = mainActivityPendingIntent(context, REQUEST_CODE, ACTION_SELECT_EXPIRING_AUDIO)
        val text = context.getString(
            R.string.expiry_warning_text,
            TimeUtils.formatDayAndTime(stoppedAt),
            TimeUtils.hoursUntil(deletionAt, System.currentTimeMillis())
        )

        // The time of a recording the user made discreetly is not for the lock screen.
        val publicVersion = baseBuilder(deletionAt)
            .setContentText(context.getString(R.string.expiry_warning_public_text))
            .setContentIntent(intent)
            .build()

        val notification = baseBuilder(deletionAt)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(intent)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .build()

        context.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
    }

    /** Gone with the audio it announces: a tap after that would have nothing to select. */
    private fun baseBuilder(deletionAt: Long) =
        NotificationCompat.Builder(context, BackRecorderApp.RECOVERY_CHANNEL_ID)
            .setTimeoutAfter((deletionAt - System.currentTimeMillis()).coerceAtLeast(1L))
            .setContentTitle(context.getString(R.string.expiry_warning_title))
            .setSmallIcon(R.drawable.ic_notification)
            .setAutoCancel(true)
}
