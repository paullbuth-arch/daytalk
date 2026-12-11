package com.daytalk.app.ui.theme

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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.sp
import com.daytalk.app.core.SogasoThemeStyle

@Immutable
data class SogasoPalette(
    val style: SogasoThemeStyle,
    val isDark: Boolean,
    val canvas: Color,
    val ambientTop: Color,
    val ambientRight: Color,
    val ambientBottom: Color,
    val glassTop: Color,
    val glassMid: Color,
    val glassBottom: Color,
    val glassElevated: Color,
    val rimTop: Color,
    val rimBottom: Color,
    val rimSoft: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val accent: Color,
    val accentSecondary: Color,
    val accentSoft: Color,
    val orbHighlight: Color,
    val orbMid: Color,
    val orbDeep: Color,
    val green: Color,
    val greenSoft: Color,
    val blue: Color,
    val purple: Color,
    val rose: Color,
    val dockBg: Color,
    val sheetBg: Color,
    val obsidianTop: Color,
    val obsidianBottom: Color,
    val obsidianText: Color,
    val obsidianMuted: Color,
)

private val GlyvaAmberPalette = SogasoPalette(
    style = SogasoThemeStyle.GLYVA_AMBER,
    isDark = true,
    canvas = Color(0xFF0B0A09),
    ambientTop = Color(0x55FF7043),
    ambientRight = Color(0x2AF2994A),
    ambientBottom = Color(0x33786052),
    glassTop = Color(0x16FFFFFF),
    glassMid = Color(0x07FFFFFF),
    glassBottom = Color(0x12FF7043),
    glassElevated = Color(0x12FFFFFF),
    rimTop = Color(0x2EFFFFFF),
    rimBottom = Color(0x20FF6E42),
    rimSoft = Color(0x17FFFFFF),
    textPrimary = Color(0xFFF5F3F0),
    textSecondary = Color(0x9EF5F3F0),
    textTertiary = Color(0x61F5F3F0),
    accent = Color(0xFFFF6E42),
    accentSecondary = Color(0xFFFF9C5A),
    accentSoft = Color(0x29FF6E42),
    orbHighlight = Color(0xFFFFB68E),
    orbMid = Color(0xFFFF6E42),
    orbDeep = Color(0xFFC73C1A),
    green = Color(0xFF4ADE80),
    greenSoft = Color(0x244ADE80),
    blue = Color(0xFF60A5FA),
    purple = Color(0xFFC084FC),
    rose = Color(0xFFFB7185),
    dockBg = Color(0xEB151312),
    sheetBg = Color(0xFF141211),
    obsidianTop = Color(0xFF1E1B1A),
    obsidianBottom = Color(0xFF12100F),
    obsidianText = Color(0xFFF5F3F0),
    obsidianMuted = Color(0x99F5F3F0),
)

private val OmoXLimePalette = SogasoPalette(
    style = SogasoThemeStyle.OMOX_LIME,
    isDark = true,
    canvas = Color(0xFF080B0A),
    ambientTop = Color(0x47A3E635),
    ambientRight = Color(0x2934D399),
    ambientBottom = Color(0x2E526E60),
    glassTop = Color(0x15FFFFFF),
    glassMid = Color(0x07FFFFFF),
    glassBottom = Color(0x15A3E635),
    glassElevated = Color(0x12FFFFFF),
    rimTop = Color(0x2EFFFFFF),
    rimBottom = Color(0x24A3E635),
    rimSoft = Color(0x17FFFFFF),
    textPrimary = Color(0xFFF1F6F3),
    textSecondary = Color(0x9EF1F6F3),
    textTertiary = Color(0x61F1F6F3),
    accent = Color(0xFFA3E635),
    accentSecondary = Color(0xFFBEF264),
    accentSoft = Color(0x29A3E635),
    orbHighlight = Color(0xFFE4FF9E),
    orbMid = Color(0xFFA3E635),
    orbDeep = Color(0xFF4D7C0F),
    green = Color(0xFF4ADE80),
    greenSoft = Color(0x244ADE80),
    blue = Color(0xFF60A5FA),
    purple = Color(0xFFC084FC),
    rose = Color(0xFFFB7185),
    dockBg = Color(0xEB0E1311),
    sheetBg = Color(0xFF101513),
    obsidianTop = Color(0xFF151C19),
    obsidianBottom = Color(0xFF0D110F),
    obsidianText = Color(0xFFF1F6F3),
    obsidianMuted = Color(0x99F1F6F3),
)

private val HeadThingPorcelainPalette = SogasoPalette(
    style = SogasoThemeStyle.HEADTHING_PORCELAIN,
    isDark = false,
    canvas = Color(0xFFF1F2EE),
    ambientTop = Color(0x5CCCF356),
    ambientRight = Color(0x29FF8A4C),
    ambientBottom = Color(0x40B4BCAF),
    glassTop = Color(0xF0FFFFFF),
    glassMid = Color(0xE0FFFFFF),
    glassBottom = Color(0xCCFFFFFF),
    glassElevated = Color(0x0D141614),
    rimTop = Color(0x22141614),
    rimBottom = Color(0x12141614),
    rimSoft = Color(0x12141614),
    textPrimary = Color(0xFF141513),
    textSecondary = Color(0x9E141513),
    textTertiary = Color(0x66141513),
    accent = Color(0xFFE85D2A),
    accentSecondary = Color(0xFFFF8247),
    accentSoft = Color(0x1FE85D2A),
    orbHighlight = Color(0xFFFFAA7E),
    orbMid = Color(0xFFF05D28),
    orbDeep = Color(0xFFB83710),
    green = Color(0xFF169C5A),
    greenSoft = Color(0x1F169C5A),
    blue = Color(0xFF2F74D0),
    purple = Color(0xFF7856D6),
    rose = Color(0xFFD94662),
    dockBg = Color(0xF2FFFFFF),
    sheetBg = Color(0xFFFAFAF7),
    obsidianTop = Color(0xFF1A1B19),
    obsidianBottom = Color(0xFF0F100F),
    obsidianText = Color(0xFFF4F5F0),
    obsidianMuted = Color(0x99F4F5F0),
)

val LocalSogasoPalette = staticCompositionLocalOf { GlyvaAmberPalette }

private val CjkLineHeightStyle = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Center,
    trim = LineHeightStyle.Trim.None,
)

private val DayTalkTypography = Typography(
    titleLarge = TextStyle(
        fontSize = 22.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeightStyle = CjkLineHeightStyle,
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 23.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeightStyle = CjkLineHeightStyle,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 22.sp,
        lineHeightStyle = CjkLineHeightStyle,
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 18.sp,
        lineHeightStyle = CjkLineHeightStyle,
    ),
    labelMedium = TextStyle(
        fontSize = 11.5.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeightStyle = CjkLineHeightStyle,
    ),
)

fun paletteFor(style: SogasoThemeStyle): SogasoPalette = when (style) {
    SogasoThemeStyle.GLYVA_AMBER -> GlyvaAmberPalette
    SogasoThemeStyle.OMOX_LIME -> OmoXLimePalette
    SogasoThemeStyle.HEADTHING_PORCELAIN -> HeadThingPorcelainPalette
}

@Composable
fun DayTalkTheme(
    style: SogasoThemeStyle = SogasoThemeStyle.GLYVA_AMBER,
    content: @Composable () -> Unit,
) {
    val palette = paletteFor(style)
    val colorScheme = if (palette.isDark) {
        darkColorScheme(
            primary = palette.textPrimary,
            onPrimary = palette.canvas,
            primaryContainer = palette.accentSoft,
            onPrimaryContainer = palette.accent,
            secondary = palette.accent,
            onSecondary = palette.canvas,
            background = palette.canvas,
            onBackground = palette.textPrimary,
            surface = palette.sheetBg,
            onSurface = palette.textPrimary,
            surfaceVariant = palette.glassElevated,
            onSurfaceVariant = palette.textSecondary,
            outline = palette.rimSoft,
            error = palette.rose,
        )
    } else {
        lightColorScheme(
            primary = palette.textPrimary,
            onPrimary = Color.White,
            primaryContainer = palette.accentSoft,
            onPrimaryContainer = palette.accent,
            secondary = palette.accent,
            onSecondary = Color.White,
            background = palette.canvas,
            onBackground = palette.textPrimary,
            surface = palette.sheetBg,
            onSurface = palette.textPrimary,
            surfaceVariant = palette.glassElevated,
            onSurfaceVariant = palette.textSecondary,
            outline = palette.rimSoft,
            error = palette.rose,
        )
    }

    CompositionLocalProvider(LocalSogasoPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = DayTalkTypography,
            content = content,
        )
    }
}
