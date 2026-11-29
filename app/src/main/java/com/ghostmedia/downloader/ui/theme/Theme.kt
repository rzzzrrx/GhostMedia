package com.ghostmedia.downloader.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val TealAccent = Color(0xFF14B8A6)
val CyanAccent = Color(0xFF4FDBC8)
val VioletAccent = Color(0xFFA0D0C6)
val EmeraldAccent = Color(0xFF4FDBC8)
val AmberAccent = Color(0xFFFFB59E)
val RoseError = Color(0xFFFFB4AB)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF4FDBC8),
    onPrimary = Color(0xFF003731),
    primaryContainer = Color(0xFF14B8A6),
    onPrimaryContainer = Color(0xFF00423B),
    secondary = Color(0xFFA0D0C6),
    onSecondary = Color(0xFF003731),
    secondaryContainer = Color(0xFF21514A),
    onSecondaryContainer = Color(0xFF92C2B8),
    tertiary = Color(0xFFFFB59E),
    onTertiary = Color(0xFF5E1800),
    tertiaryContainer = Color(0xFFF38764),
    onTertiaryContainer = Color(0xFF6C2106),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0E1513),
    onBackground = Color(0xFFDDE4E1),
    surface = Color(0xFF0E1513),
    onSurface = Color(0xFFDDE4E1),
    surfaceVariant = Color(0xFF3C4947),
    onSurfaceVariant = Color(0xFFBBCAC6),
    outline = Color(0xFF859490),
    outlineVariant = Color(0xFF3C4947),
    surfaceContainerLowest = Color(0xFF090F0E),
    surfaceContainerLow = Color(0xFF161D1B),
    surfaceContainer = Color(0xFF1A211F),
    surfaceContainerHigh = Color(0xFF252B2A),
    surfaceContainerHighest = Color(0xFF2F3634)
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF006B5F),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF14B8A6),
    onPrimaryContainer = Color(0xFF00423B),
    secondary = Color(0xFF38665F),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFB9E9E0),
    onSecondaryContainer = Color(0xFF3D6B63),
    tertiary = Color(0xFF9B4426),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF38764),
    onTertiaryContainer = Color(0xFF6C2106),
    error = Color(0xFFBA1A1A),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF93000A),
    background = Color(0xFFF4FBF8),
    onBackground = Color(0xFF161D1B),
    surface = Color(0xFFF4FBF8),
    onSurface = Color(0xFF161D1B),
    surfaceVariant = Color(0xFFD7E6E1),
    onSurfaceVariant = Color(0xFF3C4947),
    outline = Color(0xFF6C7A77),
    outlineVariant = Color(0xFFBBCAC6),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFEFF5F2),
    surfaceContainer = Color(0xFFE9EFEC),
    surfaceContainerHigh = Color(0xFFE3EAE7),
    surfaceContainerHighest = Color(0xFFDDE4E1)
)

@Composable
fun GhostMediaTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content
    )
}
