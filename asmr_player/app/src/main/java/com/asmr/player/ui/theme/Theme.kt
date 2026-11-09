package com.asmr.player.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val AsmrColorScheme = darkColorScheme(
    primary = Coral,
    onPrimary = Color(0xFF3A1106),
    primaryContainer = CoralDim,
    onPrimaryContainer = Coral,
    secondary = Mint,
    onSecondary = Color(0xFF082B24),
    secondaryContainer = MintDim,
    onSecondaryContainer = Mint,
    tertiary = Sand,
    onTertiary = Color(0xFF33271A),
    background = Ink,
    onBackground = TextPrimary,
    surface = Ink,
    onSurface = TextPrimary,
    surfaceVariant = InkCard,
    onSurfaceVariant = TextSecondary,
    surfaceContainer = InkRaised,
    surfaceContainerHigh = InkCard,
    outline = InkLine,
    outlineVariant = Color(0xFF1F232B),
    error = Danger,
    scrim = Color(0xFF000000),
)

private val AsmrShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

@Composable
fun AsmrTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AsmrColorScheme,
        typography = AsmrTypography,
        shapes = AsmrShapes,
        content = content,
    )
}
