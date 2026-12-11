package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val OkCameraDarkColorScheme = darkColorScheme(
    primary = BufferEmerald,
    onPrimary = ObsidianBg,
    primaryContainer = BufferEmeraldContainer,
    onPrimaryContainer = BufferEmerald,
    secondary = VoiceCyan,
    onSecondary = ObsidianBg,
    tertiary = RecordCrimson,
    onTertiary = TextPrimary,
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = ObsidianSurface,
    onSurface = TextPrimary,
    surfaceVariant = ObsidianSurfaceElevated,
    onSurfaceVariant = TextSecondary,
    outline = GlassBorder,
    error = RecordCrimson,
    onError = TextPrimary
)

@Composable
fun OkCameraTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = OkCameraDarkColorScheme,
        typography = AppTypography,
        content = content
    )
}
