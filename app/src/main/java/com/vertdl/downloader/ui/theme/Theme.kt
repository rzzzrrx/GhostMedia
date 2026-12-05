package com.vertdl.downloader.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.vertdl.downloader.data.model.ThemeMode

// Legacy accent aliases kept calm & harmonized for any shared references
val TealAccent = Color(0xFF2B6E63)
val CyanAccent = Color(0xFF6BB5A6)
val VioletAccent = Color(0xFF7D9E96)
val EmeraldAccent = Color(0xFF3E8E68)
val AmberAccent = Color(0xFFB87D3B)
val RoseError = Color(0xFFB84A4A)

@Immutable
data class VertDlExtendedColors(
    val isDark: Boolean,
    val cardBorder: Color,
    val success: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val chunkPalette: List<Color>
)

private val DayExtendedColors = VertDlExtendedColors(
    isDark = false,
    cardBorder = Color(0xFFDCDAD3),        // Stone Whisper
    success = Color(0xFF3E8E68),           // Calm Sage Success
    successContainer = Color(0xFFDFF0E7),
    onSuccessContainer = Color(0xFF1D4E38),
    warning = Color(0xFFB87D3B),           // Warm Amber
    warningContainer = Color(0xFFF5EAD8),
    onWarningContainer = Color(0xFF6A4519),
    chunkPalette = listOf(
        Color(0xFF2B6E63),
        Color(0xFF3D8275),
        Color(0xFF4F9486),
        Color(0xFF62A395),
        Color(0xFF39737D),
        Color(0xFF4E838C),
        Color(0xFF5D8F74),
        Color(0xFF789C86)
    )
)

private val NightExtendedColors = VertDlExtendedColors(
    isDark = true,
    cardBorder = Color(0xFF2C3330),        // Subtle Slate Line
    success = Color(0xFF6BC297),           // Soft Emerald Success
    successContainer = Color(0xFF1B3328),
    onSuccessContainer = Color(0xFFAADFC3),
    warning = Color(0xFFD6A468),           // Muted Sand Amber
    warningContainer = Color(0xFF33291C),
    onWarningContainer = Color(0xFFECD0AB),
    chunkPalette = listOf(
        Color(0xFF6BB5A6),
        Color(0xFF5B9E91),
        Color(0xFF7EC2B4),
        Color(0xFF4E8B80),
        Color(0xFF6C9EAA),
        Color(0xFF83B1BC),
        Color(0xFF6BC297),
        Color(0xFF88B49E)
    )
)

val LocalVertDlColors = staticCompositionLocalOf { DayExtendedColors }

/**
 * Day Mode — "Warm Stone": low-glare alabaster & linen paper tones, never harsh pure white.
 */
private val DayColorScheme = lightColorScheme(
    primary = Color(0xFF2B6E63),            // Mineral Sage-Teal
    onPrimary = Color(0xFFF8F7F4),
    primaryContainer = Color(0xFFDCECE8),   // Mist Sage
    onPrimaryContainer = Color(0xFF143D36), // Deep Pine Ink
    secondary = Color(0xFF4C635E),
    onSecondary = Color(0xFFF8F7F4),
    secondaryContainer = Color(0xFFDCECE8),
    onSecondaryContainer = Color(0xFF143D36),
    tertiary = Color(0xFF8F6538),
    onTertiary = Color(0xFFF8F7F4),
    tertiaryContainer = Color(0xFFF2E6D6),
    onTertiaryContainer = Color(0xFF4B3215),
    error = Color(0xFFB84A4A),              // Muted Terracotta
    onError = Color(0xFFF8F7F4),
    errorContainer = Color(0xFFF5E1E1),
    onErrorContainer = Color(0xFF722424),
    background = Color(0xFFF2F1ED),         // Warm Alabaster
    onBackground = Color(0xFF1C211F),       // Deep Slate Ink
    surface = Color(0xFFF2F1ED),
    onSurface = Color(0xFF1C211F),
    surfaceVariant = Color(0xFFE6E4DD),
    onSurfaceVariant = Color(0xFF5A635E),   // Muted Olive-Slate
    outline = Color(0xFF878F8A),
    outlineVariant = Color(0xFFDCDAD3),     // Stone Whisper
    surfaceContainerLowest = Color(0xFFFAF9F6),
    surfaceContainerLow = Color(0xFFF8F7F4),// Linen Surface (cards & bars)
    surfaceContainer = Color(0xFFEAE8E2),   // Soft Pebble
    surfaceContainerHigh = Color(0xFFE4E2DB),
    surfaceContainerHighest = Color(0xFFDCDAD3)
)

/**
 * Night Mode — "Muted Slate": calm deep graphite & charcoal, never pure black or flashy neon.
 */
private val NightColorScheme = darkColorScheme(
    primary = Color(0xFF6BB5A6),            // Muted Seafoam Sage
    onPrimary = Color(0xFF102420),
    primaryContainer = Color(0xFF1E332F),   // Deep Pine Tint
    onPrimaryContainer = Color(0xFFC5E6DF), // Pale Seafoam Ink
    secondary = Color(0xFF8FB0A8),
    onSecondary = Color(0xFF142622),
    secondaryContainer = Color(0xFF1E332F),
    onSecondaryContainer = Color(0xFFC5E6DF),
    tertiary = Color(0xFFD6A468),
    onTertiary = Color(0xFF332310),
    tertiaryContainer = Color(0xFF33291C),
    onTertiaryContainer = Color(0xFFECD0AB),
    error = Color(0xFFD97A7A),              // Soft Clay Rose
    onError = Color(0xFF381313),
    errorContainer = Color(0xFF3A2121),
    onErrorContainer = Color(0xFFF3C5C5),
    background = Color(0xFF121514),         // Deep Graphite
    onBackground = Color(0xFFE6E8E6),       // Soft Mist
    surface = Color(0xFF121514),
    onSurface = Color(0xFFE6E8E6),
    surfaceVariant = Color(0xFF232826),
    onSurfaceVariant = Color(0xFF949E99),   // Calm Pewter
    outline = Color(0xFF66706B),
    outlineVariant = Color(0xFF2C3330),     // Subtle Slate Line
    surfaceContainerLowest = Color(0xFF0E1110),
    surfaceContainerLow = Color(0xFF1A1E1D),// Elevated Slate (cards & bars)
    surfaceContainer = Color(0xFF232826),   // Soft Charcoal
    surfaceContainerHigh = Color(0xFF292F2D),
    surfaceContainerHighest = Color(0xFF2C3330)
)

private val VertDlTypography = Typography(
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.4).sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 17.sp,
        lineHeight = 23.sp,
        letterSpacing = (-0.2).sp
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.5.sp,
        lineHeight = 18.sp
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 13.5.sp,
        lineHeight = 18.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 11.5.sp,
        lineHeight = 16.sp
    )
)

@Composable
fun resolveDarkTheme(mode: ThemeMode): Boolean = when (mode) {
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
    ThemeMode.DAY -> false
    ThemeMode.NIGHT -> true
}

@Composable
fun VertDlTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) NightColorScheme else DayColorScheme
    val extendedColors = if (darkTheme) NightExtendedColors else DayExtendedColors
    CompositionLocalProvider(LocalVertDlColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = VertDlTypography,
            content = content
        )
    }
}
