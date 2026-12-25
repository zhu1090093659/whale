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
    outlineVariant = Color(0xFFE6E9EE),
    secondary = Color(0xFF55607A),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE3EBFD),
    onSecondaryContainer = Color(0xFF1D3F86),
    tertiary = Color(0xFF0B7A75),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFD5F0EE),
    onTertiaryContainer = Color(0xFF053B38),
    // Material falls back to its purple baseline for every container role left undefined.
    surfaceBright = Color.White,
    surfaceDim = Color(0xFFE4E7EC),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF7F8FA),
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Color(0xFFF0F2F5),
    error = Color(0xFFBA1A1A),
    errorContainer = Color(0xFFFCE8E6),
    onErrorContainer = Color(0xFF5C1310),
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
    outlineVariant = Color(0xFF2C3037),
    secondary = Color(0xFFB4C0DA),
    onSecondary = Color(0xFF1E293D),
    secondaryContainer = Color(0xFF2A3A5C),
    onSecondaryContainer = Color(0xFFDCE6FF),
    tertiary = Color(0xFF4DB6AC),
    onTertiary = Color(0xFF003733),
    tertiaryContainer = Color(0xFF0C4F4B),
    onTertiaryContainer = Color(0xFFCDEFEC),
    surfaceBright = Color(0xFF2F333B),
    surfaceDim = Color(0xFF111318),
    surfaceContainerLowest = Color(0xFF0D0F13),
    surfaceContainerLow = Color(0xFF16181D),
    surfaceContainer = Color(0xFF191B20),
    surfaceContainerHigh = Color(0xFF22252B),
    surfaceContainerHighest = Color(0xFF2A2D34),
    error = Color(0xFFFFB4AB),
    errorContainer = Color(0xFF5C1A1A),
    onErrorContainer = Color(0xFFFFDAD6),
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
