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
 * `MainActivity` is the top of the task; `CLEAR_TOP` reaches it when something else sits above it
 * — and reaches it *by finishing* that activity. An activity started for a result lives in this
 * task, so a tap over the SAF picker, Play's purchase sheet or Drive's consent screen cancels
 * that sheet, which every one of those paths already handles as an ordinary Back. The trade is
 * deliberate: without `CLEAR_TOP` the tap would stack a second `MainActivity` over the sheet,
 * which is the defect this exists to prevent. `CLEAR_TOP` without `SINGLE_TOP` would destroy and
 * recreate a default-launch-mode activity instead of delivering `onNewIntent`, which loses
 * exactly the state this exists to keep.
 */
internal const val MAIN_ACTIVITY_CONTENT_FLAGS =
    Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP

/** Opens the app with the audio about to be deleted selected (#239). */
const val ACTION_SELECT_EXPIRING_AUDIO = "com.backrecorderapp.SELECT_EXPIRING_AUDIO"

/** Takes the user to the main screen from whichever one they left open (#190). */
internal const val EXTRA_SHOW_MAIN_SCREEN = "com.backrecorderapp.SHOW_MAIN_SCREEN"

internal fun mainActivityIntent(context: Context, action: String? = null): Intent =
    Intent(context, MainActivity::class.java)
        .addFlags(MAIN_ACTIVITY_CONTENT_FLAGS)
        .setAction(action)
        .putExtra(EXTRA_SHOW_MAIN_SCREEN, true)

/**
 * [requestCode] only has to keep a notification's intent from colliding with a different one the
 * same component posts; identical intents may share it. One carrying an [action] needs its own,
 * since `FLAG_UPDATE_CURRENT` would otherwise rewrite another notification's intent with it.
 */
internal fun mainActivityPendingIntent(
    context: Context,
    requestCode: Int = 0,
    action: String? = null
): PendingIntent =
    PendingIntent.getActivity(
        context,
        requestCode,
        mainActivityIntent(context, action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
