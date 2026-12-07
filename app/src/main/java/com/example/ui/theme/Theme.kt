package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val HorizonDarkColorScheme =
  darkColorScheme(
    primary = CyanTelemetry,
    onPrimary = ObsidianBg,
    primaryContainer = CockpitSurfaceElevated,
    onPrimaryContainer = CyanTelemetry,
    secondary = HorizonGold,
    onSecondary = ObsidianBg,
    tertiary = EmeraldLock,
    error = RecordRed,
    background = ObsidianBg,
    onBackground = InkPrimary,
    surface = CockpitSurface,
    onSurface = InkPrimary,
    surfaceVariant = CockpitSurfaceElevated,
    onSurfaceVariant = InkSecondary,
    outline = CockpitOutline,
  )

@Composable
fun MyApplicationTheme(
  content: @Composable () -> Unit,
) {
  MaterialTheme(
    colorScheme = HorizonDarkColorScheme,
    typography = Typography,
    content = content,
  )
}
