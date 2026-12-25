package dev.dsh.whale.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

val WhaleBlue = Color(0xFF4176E6)
val WhaleBlueDark = Color(0xFF9BB7FF)
private val LightColors = lightColorScheme(
    primary = WhaleBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE8EEFF),
    onPrimaryContainer = Color(0xFF102A56),
    background = Color(0xFFF7F8FA),
    surface = Color.White,
    surfaceVariant = Color(0xFFF0F2F5),
    onSurface = Color(0xFF17191D),
    onSurfaceVariant = Color(0xFF5F6570),
    outline = Color(0xFFE0E3E8),
    error = Color(0xFFBA1A1A),
)
private val DarkColors = darkColorScheme(
    primary = WhaleBlueDark,
    onPrimary = Color(0xFF0B2148),
    primaryContainer = Color(0xFF243D68),
    onPrimaryContainer = Color(0xFFE8EEFF),
    background = Color(0xFF111318),
    surface = Color(0xFF191B20),
    surfaceVariant = Color(0xFF24272E),
    onSurface = Color(0xFFE5E7EB),
    onSurfaceVariant = Color(0xFFB1B5BE),
    outline = Color(0xFF3B3F47),
)

@Composable
fun WhaleTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            WindowCompat.setDecorFitsSystemWindows(window, false)
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = androidx.compose.material3.Typography(),
        content = content,
    )
}
