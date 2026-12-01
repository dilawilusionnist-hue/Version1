package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val ArcanaDarkColorScheme =
  darkColorScheme(
    primary = ChampagneGold,
    onPrimary = ObsidianBg,
    primaryContainer = Color(0xFF322710),
    onPrimaryContainer = ChampagneGoldBright,
    secondary = Color(0xFFC2AD7C),
    onSecondary = ObsidianBg,
    secondaryContainer = ObsidianCardElevated,
    onSecondaryContainer = SilverText,
    tertiary = CrimsonSuit,
    onTertiary = Color.White,
    background = ObsidianBg,
    onBackground = SilverText,
    surface = ObsidianSurface,
    onSurface = SilverText,
    surfaceVariant = ObsidianCard,
    onSurfaceVariant = MutedText,
    outline = ObsidianBorder,
    error = CrimsonSuit,
    onError = Color.White,
  )

@Composable
fun ArcanaTheme(content: @Composable () -> Unit) {
  MaterialTheme(
    colorScheme = ArcanaDarkColorScheme,
    typography = ArcanaTypography,
    content = content,
  )
}
