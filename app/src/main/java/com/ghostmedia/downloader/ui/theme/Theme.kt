package com.ghostmedia.downloader.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val CyanAccent = Color(0xFF38BDF8)
val VioletAccent = Color(0xFFA78BFA)
val EmeraldAccent = Color(0xFF34D399)
val AmberAccent = Color(0xFFFBBF24)
val RoseError = Color(0xFFF87171)

private val DarkColors = darkColorScheme(
    primary = CyanAccent,
    onPrimary = Color(0xFF04131E),
    primaryContainer = Color(0xFF0E3A54),
    onPrimaryContainer = Color(0xFFBAE6FD),
    secondary = VioletAccent,
    onSecondary = Color(0xFF1A0B3B),
    secondaryContainer = Color(0xFF2E1E5C),
    onSecondaryContainer = Color(0xFFEDE9FE),
    tertiary = EmeraldAccent,
    background = Color(0xFF090E1A),
    onBackground = Color(0xFFE6EDF7),
    surface = Color(0xFF111827),
    onSurface = Color(0xFFE6EDF7),
    surfaceVariant = Color(0xFF1C263B),
    onSurfaceVariant = Color(0xFF9FB0C7),
    outline = Color(0xFF334155),
    error = RoseError
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF0284C7),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE0F2FE),
    onPrimaryContainer = Color(0xFF0C4A6E),
    secondary = Color(0xFF7C3AED),
    onSecondary = Color.White,
    tertiary = Color(0xFF059669),
    background = Color(0xFFF8FAFC),
    onBackground = Color(0xFF0F172A),
    surface = Color.White,
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFE2E8F0),
    onSurfaceVariant = Color(0xFF475569)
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
