package com.nightread.pixiv.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private val LightColors = lightColorScheme(
    primary = Color(0xFF8E3B26),
    onPrimary = Color(0xFFFFF7F1),
    primaryContainer = Color(0xFFF4D9CC),
    onPrimaryContainer = Color(0xFF3B140A),
    secondary = Color(0xFF6E5A44),
    background = Color(0xFFF7F2E8),
    onBackground = Color(0xFF241F1C),
    surface = Color(0xFFFDF9F2),
    onSurface = Color(0xFF241F1C),
    surfaceVariant = Color(0xFFEDE4D6),
    onSurfaceVariant = Color(0xFF5A5148),
    outline = Color(0xFF8C7F70),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFE6A183),
    onPrimary = Color(0xFF3C1105),
    primaryContainer = Color(0xFF5C2917),
    onPrimaryContainer = Color(0xFFFFDBCE),
    secondary = Color(0xFFCFB9A0),
    background = Color(0xFF151210),
    onBackground = Color(0xFFE8DFD4),
    surface = Color(0xFF1D1915),
    onSurface = Color(0xFFE8DFD4),
    surfaceVariant = Color(0xFF2A2520),
    onSurfaceVariant = Color(0xFFC7BBAE),
    outline = Color(0xFF8A7F72),
)

private val AppTypography = Typography(
    titleLarge = TextStyle(fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, fontSize = 21.sp),
    titleMedium = TextStyle(fontFamily = FontFamily.Serif, fontWeight = FontWeight.Medium, fontSize = 17.sp),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontSize = 13.sp, lineHeight = 19.sp),
)

@Composable
fun NightReadTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = AppTypography,
        content = content,
    )
}

enum class ReaderTheme(val label: String) {
    PAPER("纸白"),
    SEPIA("米黄"),
    NIGHT("夜间"),
    FOREST("墨绿"),
}

data class ReaderPalette(val background: Color, val text: Color, val secondary: Color, val accent: Color)

fun paletteOf(theme: ReaderTheme): ReaderPalette = when (theme) {
    ReaderTheme.PAPER -> ReaderPalette(Color(0xFFFDFBF7), Color(0xFF1F1F1F), Color(0xFF8A857D), Color(0xFF8E3B26))
    ReaderTheme.SEPIA -> ReaderPalette(Color(0xFFF4ECD8), Color(0xFF3B3226), Color(0xFF8B7C60), Color(0xFF8A5A2B))
    ReaderTheme.NIGHT -> ReaderPalette(Color(0xFF121212), Color(0xFFB9B4AC), Color(0xFF6C6862), Color(0xFFD98C6A))
    ReaderTheme.FOREST -> ReaderPalette(Color(0xFF16211C), Color(0xFFC3CFC5), Color(0xFF7C8C82), Color(0xFF8FC3A6))
}

fun readerThemeOf(index: Int): ReaderTheme = ReaderTheme.entries.getOrElse(index) { ReaderTheme.SEPIA }
