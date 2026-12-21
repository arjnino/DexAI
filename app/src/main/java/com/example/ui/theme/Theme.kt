package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val DexAIDarkColorScheme = darkColorScheme(
    primary = CyanPrimary,
    onPrimary = ObsidianCanvas,
    primaryContainer = CyanContainerDark,
    onPrimaryContainer = CyanBright,
    secondary = CyanBright,
    onSecondary = ObsidianCanvas,
    background = ObsidianCanvas,
    onBackground = IceWhite,
    surface = MidnightSurface,
    onSurface = IceWhite,
    surfaceVariant = SlateCard,
    onSurfaceVariant = CoolMuted,
    surfaceContainerHigh = SlateElevated,
    outline = SlateOutline,
    outlineVariant = SlateElevated
)

private val DexAILightColorScheme = lightColorScheme(
    primary = CyanDeep,
    onPrimary = DaylightSurface,
    primaryContainer = CyanContainerLight,
    onPrimaryContainer = InkDark,
    secondary = CyanDeep,
    onSecondary = DaylightSurface,
    background = DaylightCanvas,
    onBackground = InkDark,
    surface = DaylightSurface,
    onSurface = InkDark,
    surfaceVariant = DaylightCard,
    onSurfaceVariant = InkMuted,
    surfaceContainerHigh = DaylightCard,
    outline = DaylightOutline,
    outlineVariant = DaylightCard
)

private val DexAIShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp)
)

@Composable
fun DexAITheme(
    darkTheme: Boolean,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DexAIDarkColorScheme else DexAILightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = DexAITypography,
        shapes = DexAIShapes,
        content = content
    )
}
