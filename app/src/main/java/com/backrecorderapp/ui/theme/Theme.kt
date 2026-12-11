package com.backrecorderapp.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

// Both schemes set every error role explicitly, because Material's defaults are unreadable on
// Red500: white (the light default for onError) reaches only 3.8:1 and the dark scheme's dark-red
// default is worse, so anything pairing error with onError inherited a label below WCAG AA (#175).
// error itself stays Red500 so that error *text* keeps its 4.7:1 on the dark scheme's Gray900
// background; the Start button takes the darker errorContainer instead, which carries White at
// 4.8:1.
internal val DarkColorScheme = darkColorScheme(
    primary = Blue500,
    onPrimary = White,
    primaryContainer = Blue700,
    secondary = Cyan500,
    background = Gray900,
    surface = Gray800,
    surfaceVariant = Gray700,
    onBackground = Gray100,
    onSurface = Gray200,
    onSurfaceVariant = Gray400,
    error = Red500,
    onError = Gray900,
    errorContainer = Red600,
    onErrorContainer = White
)

internal val LightColorScheme = lightColorScheme(
    primary = Blue700,
    onPrimary = White,
    primaryContainer = Blue500,
    secondary = Cyan500,
    background = Gray100,
    surface = White,
    surfaceVariant = Gray200,
    onBackground = Gray900,
    onSurface = Gray800,
    onSurfaceVariant = Gray600,
    error = Red500,
    onError = Gray900,
    errorContainer = Red600,
    onErrorContainer = White
)

@Composable
fun BackRecorderTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            // No statusBarColor write: the setter is a deprecated no-op on API 35+, but below
            // 35 it is still honoured and would repaint the bar opaque over the transparent one
            // enableEdgeToEdge() sets in MainActivity. Only the icon tint is ours.
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !darkTheme
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}
