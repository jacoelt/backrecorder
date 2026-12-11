package com.backrecorderapp.notification

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.backrecorderapp.MainActivity

/**
 * The flags every notification's content intent carries, so a tap brings the running UI forward
 * instead of starting a second `MainActivity` over it — one with its own NavGraph and its own view
 * models, which a Back press then slides off to reveal the first (#139).
 *
 * The pair is deliberate. `SINGLE_TOP` covers the common case in this single-activity app, where
 * `MainActivity` is the top of the task; `CLEAR_TOP` is what reuses the instance when something
 * else sits above it — a SAF picker, Play's purchase sheet, Drive's consent screen. `CLEAR_TOP`
 * without `SINGLE_TOP` would destroy and recreate a default-launch-mode activity instead of
 * delivering `onNewIntent`, which loses exactly the state this exists to keep.
 */
internal const val MAIN_ACTIVITY_CONTENT_FLAGS =
    Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP

internal fun mainActivityIntent(context: Context): Intent =
    Intent(context, MainActivity::class.java).addFlags(MAIN_ACTIVITY_CONTENT_FLAGS)

/**
 * [requestCode] only has to keep a notification's intent from colliding with a different one the
 * same component posts; identical intents may share it.
 */
internal fun mainActivityPendingIntent(context: Context, requestCode: Int = 0): PendingIntent =
    PendingIntent.getActivity(
        context,
        requestCode,
        mainActivityIntent(context),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
