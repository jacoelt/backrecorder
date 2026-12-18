package com.backrecorderapp.notification

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import com.backrecorderapp.BackRecorderApp
import com.backrecorderapp.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * Tells a user who left the screen mid-save that it failed (issue #111). A seam for the reason
 * `UploadFailureNotifier` is one: `NotificationCompat.build()` throws on the JVM.
 */
interface SaveFailureNotifier {
    fun notifySaveFailed()
}

class SystemSaveFailureNotifier @Inject constructor(
    @ApplicationContext private val context: Context
) : SaveFailureNotifier {

    private companion object {
        /** Clear of the recording service (1, 2), the recovery notice (100) and upload failures (1000+). */
        const val NOTIFICATION_ID = 200
    }

    override fun notifySaveFailed() {
        val intent = mainActivityPendingIntent(context)

        // The recovery channel, not the quiet cloud one: the audio is still only in the rolling
        // buffer, and the buffer's retention deletes it unless the user saves it again.
        val notification = NotificationCompat.Builder(context, BackRecorderApp.RECOVERY_CHANNEL_ID)
            .setContentTitle(context.getString(R.string.save_failed_title))
            .setContentText(context.getString(R.string.save_failed_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(intent)
            .setAutoCancel(true)
            .build()

        context.getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification)
    }
}
