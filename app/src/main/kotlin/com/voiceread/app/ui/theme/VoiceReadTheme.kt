package com.voiceread.app.ui.theme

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
import com.voiceread.book.tr

enum class ReaderThemeMode(val displayName: String) {
    MORNING_PAPER(tr("暖润纸感", "Warm paper")),
    WARM_PARCHMENT(tr("复古羊皮", "Parchment")),
    OBSIDIAN_NIGHT(tr("极夜墨黑", "Night"))
}

@Immutable
data class VoiceReadColors(
    val background: Color,
    val surface: Color,
    val chromeSurface: Color,
    val surfaceElevated: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val accent: Color,
    val accentSoft: Color,
    val hairline: Color,
    val activeHighlightBg: Color,
    val maleBadge: Color,
    val femaleBadge: Color,
    val isDark: Boolean
)

/** 默认主题：柔和暖润的燕麦奶油纸感 + 与新版书声图标呼应的深松石墨绿点缀 */
val MorningPaperColors = VoiceReadColors(
    background = Color(0xFFF5ECE0),
    surface = Color(0xFFFFFCF7),
    chromeSurface = Color(0xFFEDE0CE),
    surfaceElevated = Color(0xFFE7D8C3),
    textPrimary = Color(0xFF201A14),
    textSecondary = Color(0xFF716354),
    accent = Color(0xFF0A6655),
    accentSoft = Color(0xFFDCEEE8),
    hairline = Color(0xFFDCCBB4),
    activeHighlightBg = Color(0xFFD5EBE4),
    maleBadge = Color(0xFF0369A1),
    femaleBadge = Color(0xFFBE185D),
    isDark = false
)

val WarmParchmentColors = VoiceReadColors(
    background = Color(0xFFEEE1C6),
    surface = Color(0xFFF8EEDB),
    chromeSurface = Color(0xFFE5D4B5),
    surfaceElevated = Color(0xFFE0CCA8),
    textPrimary = Color(0xFF2B2118),
    textSecondary = Color(0xFF7A664E),
    accent = Color(0xFF9A4608),
    accentSoft = Color(0xFFFAE6C3),
    hairline = Color(0xFFD2BC95),
    activeHighlightBg = Color(0xFFF6D9A5),
    maleBadge = Color(0xFF0369A1),
    femaleBadge = Color(0xFFBE185D),
    isDark = false
)

val ObsidianNightColors = VoiceReadColors(
    background = Color(0xFF0D0E12),
    surface = Color(0xFF161922),
    chromeSurface = Color(0xFF141720),
    surfaceElevated = Color(0xFF202533),
    textPrimary = Color(0xFFEAE6DF),
    textSecondary = Color(0xFF9CA3AF),
    accent = Color(0xFF2DD4BF),
    accentSoft = Color(0xFF13332F),
    hairline = Color(0xFF272D3E),
    activeHighlightBg = Color(0xFF173D38),
    maleBadge = Color(0xFF38BDF8),
    femaleBadge = Color(0xFFF472B6),
    isDark = true
)

val LocalVoiceReadColors = staticCompositionLocalOf { MorningPaperColors }

private val EditorialTypography = Typography(
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        letterSpacing = (-0.5).sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp,
        letterSpacing = (-0.2).sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.5.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.Normal,
        fontSize = 17.sp,
        lineHeight = 29.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 21.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        letterSpacing = 0.2.sp
    )
)

@Composable
fun VoiceReadTheme(
    mode: ReaderThemeMode = ReaderThemeMode.MORNING_PAPER,
    content: @Composable () -> Unit
) {
    val palette = when (mode) {
        ReaderThemeMode.MORNING_PAPER -> MorningPaperColors
        ReaderThemeMode.WARM_PARCHMENT -> WarmParchmentColors
        ReaderThemeMode.OBSIDIAN_NIGHT -> ObsidianNightColors
    }
    val materialScheme = if (palette.isDark) {
        darkColorScheme(
            primary = palette.accent,
            background = palette.background,
            surface = palette.surface,
            onPrimary = Color(0xFF0A1F1C),
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary
        )
    } else {
        lightColorScheme(
            primary = palette.accent,
            background = palette.background,
            surface = palette.surface,
            onPrimary = Color.White,
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary
        )
    }

    CompositionLocalProvider(LocalVoiceReadColors provides palette) {
        MaterialTheme(
            colorScheme = materialScheme,
            typography = EditorialTypography,
            content = content
        )
    }
}
