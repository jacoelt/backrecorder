package com.backrecorderapp.notification

import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.backrecorderapp.BackRecorderApp
import com.backrecorderapp.R

/** Opens the app and starts recording again, after a reboot stopped it (#244). */
const val ACTION_RESUME_RECORDING = "com.backrecorderapp.RESUME_RECORDING"

/**
 * Tells the user a reboot stopped their recording and offers to resume it (#244). Resuming goes
 * through the app rather than a service `PendingIntent`: only a service started while the app is
 * in front of the user gets the microphone.
 */
fun notifyRecordingInterruptedByReboot(context: Context) {
    if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
        Log.w(TAG, "Recording was interrupted by a reboot but notifications are disabled; the user was not told")
        return
    }

    val resume = mainActivityPendingIntent(context, RESUME_REQUEST_CODE, ACTION_RESUME_RECORDING)
    // That a recording was running is not for the lock screen.
    val publicVersion = NotificationCompat.Builder(context, BackRecorderApp.RECOVERY_CHANNEL_ID)
        .setContentTitle(context.getString(R.string.notification_recording_failed_title))
        .setSmallIcon(R.drawable.ic_notification)
        .setContentIntent(mainActivityPendingIntent(context))
        .build()
    val notification = NotificationCompat.Builder(context, BackRecorderApp.RECOVERY_CHANNEL_ID)
        .setContentTitle(context.getString(R.string.recording_interrupted_title))
        .setContentText(context.getString(R.string.recording_interrupted_text))
        .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(R.string.recording_interrupted_text)))
        .setSmallIcon(R.drawable.ic_notification)
        .setContentIntent(mainActivityPendingIntent(context))
        .addAction(0, context.getString(R.string.recording_interrupted_resume), resume)
        .setAutoCancel(true)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setPublicVersion(publicVersion)
        .build()

    runCatching {
        context.getSystemService(NotificationManager::class.java).notify(RECORDING_INTERRUPTED_NOTIFICATION_ID, notification)
    }.exceptionOrNull()?.let { Log.e(TAG, "Could not post the recording-interrupted notification", it) }
}

/** Clear of the service (1, 2), the recovery notice (100), the save failure (200) and expiry (300). */
internal const val RECORDING_INTERRUPTED_NOTIFICATION_ID = 400
private const val RESUME_REQUEST_CODE = 400
private const val TAG = "RecordingInterrupted"
