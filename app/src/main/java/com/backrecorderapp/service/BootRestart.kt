package com.backrecorderapp.service

import android.os.Build

enum class BootRestart {
    NONE,

    /** Start the recording service straight from `BOOT_COMPLETED`. */
    RESTART,

    /** Tell the user the recording stopped, and let them resume it from the app. */
    OFFER_RESUME
}

/**
 * From Android 11 a foreground service started by `BOOT_COMPLETED` is denied while-in-use access
 * to the microphone, and `RECORD_AUDIO` granted "while using the app" is exactly that: the service
 * comes up with its notification and records silence (#244). From Android 14 the same start
 * throws, and from 15 a boot receiver may not start a microphone service at all. Only an app the
 * user has in front of them can start one, so from Android 11 the restart is handed to the user.
 */
fun bootRestartFor(wasRecording: Boolean, sdkInt: Int): BootRestart = when {
    !wasRecording -> BootRestart.NONE
    sdkInt >= Build.VERSION_CODES.R -> BootRestart.OFFER_RESUME
    else -> BootRestart.RESTART
}
