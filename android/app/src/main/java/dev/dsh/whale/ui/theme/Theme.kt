package dev.dsh.whale.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

/** The brand fill. White sits on it at 4.23:1, so it carries labels and glyphs, never body text. */
val WhaleBlue = Color(0xFF4176E6)

/**
 * Roles Material has no slot for. Surfaces step up in three rungs: canvas, card, raised (inputs, chips, bubbles);
 * a page never needs an outline to separate two of them. State hues are shared by every screen.
 */
@Immutable
data class WhaleColors(
    val isDark: Boolean,
    val canvas: Color,
    val card: Color,
    val raised: Color,
    val pressed: Color,
    val hairline: Color,
    val text: Color,
    val textMuted: Color,
    val textFaint: Color,
    val accent: Color,
    val accentFill: Color,
    val onAccentFill: Color,
    val accentSoft: Color,
    val success: Color,
    val running: Color,
    val warning: Color,
    val danger: Color,
) {
    /** Tinted ground for a badge or icon tile of the given state hue. */
    fun soft(hue: Color): Color = hue.copy(alpha = if (isDark) 0.16f else 0.11f)
}

private val Light = WhaleColors(
    isDark = false,
    canvas = Color(0xFFF6F7F9),
    card = Color(0xFFFFFFFF),
    raised = Color(0xFFE9ECF2),
    pressed = Color(0xFFDCE0E8),
    hairline = Color(0xFFE7E9EE),
    text = Color(0xFF14171D),
    textMuted = Color(0xFF5A616E),
    textFaint = Color(0xFF5F6673),
    accent = Color(0xFF2E5CC0),
    accentFill = WhaleBlue,
    onAccentFill = Color.White,
    accentSoft = Color(0xFFE6EDFD),
    success = Color(0xFF146638),
    running = Color(0xFF08655F),
    warning = Color(0xFF824C00),
    danger = Color(0xFFAB2A22),
)

private val Dark = WhaleColors(
    isDark = true,
    canvas = Color(0xFF0E1013),
    card = Color(0xFF17191E),
    raised = Color(0xFF21242B),
    pressed = Color(0xFF2B2F38),
    hairline = Color(0xFF252931),
    text = Color(0xFFECEEF2),
    textMuted = Color(0xFFA2A8B4),
    textFaint = Color(0xFF858C9A),
    accent = Color(0xFF85ABFF),
    accentFill = WhaleBlue,
    onAccentFill = Color.White,
    accentSoft = Color(0xFF1C2A48),
    success = Color(0xFF5CCB8A),
    running = Color(0xFF4CC2B4),
    warning = Color(0xFFF0B35A),
    danger = Color(0xFFFF8F86),
)

private val LocalWhaleColors = staticCompositionLocalOf { Dark }

object WhaleTheme {
    val colors: WhaleColors
        @Composable @ReadOnlyComposable get() = LocalWhaleColors.current
}

// Material falls back to its purple baseline for every role left undefined, so each one is mapped.
private fun WhaleColors.toMaterial() = (if (isDark) darkColorScheme() else lightColorScheme()).copy(
    primary = accent,
    onPrimary = if (isDark) Color(0xFF0B1B3D) else Color.White,
    primaryContainer = accentSoft,
    onPrimaryContainer = if (isDark) Color(0xFFD3E0FF) else Color(0xFF1B3D8C),
    inversePrimary = accentFill,
    secondary = textMuted,
    onSecondary = card,
    secondaryContainer = raised,
    onSecondaryContainer = text,
    tertiary = running,
    onTertiary = if (isDark) Color(0xFF00332F) else Color.White,
    tertiaryContainer = if (isDark) Color(0xFF123A37) else Color(0xFFD8F0EE),
    onTertiaryContainer = if (isDark) Color(0xFFCDEFEC) else Color(0xFF053B38),
    background = canvas,
    onBackground = text,
    surface = card,
    onSurface = text,
    surfaceVariant = raised,
    onSurfaceVariant = textMuted,
    surfaceTint = Color.Transparent,
    inverseSurface = text,
    inverseOnSurface = card,
    outline = if (isDark) Color(0xFF3A3F4A) else Color(0xFFD3D7DF),
    outlineVariant = hairline,
    surfaceBright = pressed,
    surfaceDim = canvas,
    surfaceContainerLowest = canvas,
    surfaceContainerLow = card,
    surfaceContainer = card,
    surfaceContainerHigh = if (isDark) Color(0xFF1C1F25) else card,
    surfaceContainerHighest = raised,
    error = danger,
    onError = if (isDark) Color(0xFF3B0906) else Color.White,
    errorContainer = if (isDark) Color(0xFF3A1C1C) else Color(0xFFFCEAE8),
    onErrorContainer = if (isDark) Color(0xFFFFD9D5) else Color(0xFF6B1711),
)

private fun type(size: TextUnit, line: TextUnit, weight: FontWeight, tracking: TextUnit = 0.sp) = TextStyle(
    fontSize = size,
    lineHeight = line,
    fontWeight = weight,
    // Latin tracking pulls CJK apart; the Material defaults add it to every body and label size.
    letterSpacing = tracking,
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
)

private val WhaleTypography = Typography(
    displayLarge = type(40.sp, 48.sp, FontWeight.Bold, (-0.02).em),
    displayMedium = type(34.sp, 42.sp, FontWeight.Bold, (-0.02).em),
    displaySmall = type(30.sp, 38.sp, FontWeight.Bold, (-0.01).em),
    headlineLarge = type(26.sp, 34.sp, FontWeight.Bold, (-0.01).em),
    headlineMedium = type(23.sp, 31.sp, FontWeight.SemiBold),
    headlineSmall = type(20.sp, 28.sp, FontWeight.SemiBold),
    titleLarge = type(18.sp, 26.sp, FontWeight.SemiBold),
    titleMedium = type(16.sp, 23.sp, FontWeight.SemiBold),
    titleSmall = type(14.5.sp, 21.sp, FontWeight.SemiBold),
    bodyLarge = type(16.sp, 24.sp, FontWeight.Normal),
    bodyMedium = type(14.5.sp, 21.5.sp, FontWeight.Normal),
    bodySmall = type(13.sp, 19.sp, FontWeight.Normal),
    labelLarge = type(14.sp, 20.sp, FontWeight.Medium),
    labelMedium = type(12.5.sp, 17.sp, FontWeight.Medium),
    labelSmall = type(11.5.sp, 16.sp, FontWeight.Medium),
)

private val WhaleShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

@Composable
fun WhaleTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val view = LocalView.current
    val window = (view.context as? Activity)?.window
    if (!view.isInEditMode && window != null) {
        SideEffect {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }
    val colors = if (darkTheme) Dark else Light
    CompositionLocalProvider(LocalWhaleColors provides colors) {
        MaterialTheme(colorScheme = colors.toMaterial(), typography = WhaleTypography, shapes = WhaleShapes, content = content)
    }
}
