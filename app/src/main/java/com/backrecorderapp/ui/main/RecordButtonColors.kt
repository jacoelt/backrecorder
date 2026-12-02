package com.backrecorderapp.ui.main

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color

internal data class RecordButtonColors(val container: Color, val content: Color)

// Stop sits on surfaceVariant, so its label must take the on-surface colour: the Button default
// is onPrimary (white), which on the light scheme's Gray200 made Stop look disabled (#169).
internal fun recordButtonColors(isRecording: Boolean, scheme: ColorScheme): RecordButtonColors =
    if (isRecording) {
        RecordButtonColors(container = scheme.surfaceVariant, content = scheme.onSurface)
    } else {
        RecordButtonColors(container = scheme.error, content = scheme.onPrimary)
    }
