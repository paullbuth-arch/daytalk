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

/**
 * 炭墨黑主题（Editorial Charcoal Dark：克制纯炭底 + 极细 1px 描边 + 暖象牙文字 + 温和赤陶橙点睛）。
 */
private val EditorialCharcoalDarkPalette = SogasoPalette(
    style = SogasoThemeStyle.GLYVA_AMBER,
    isDark = true,
    canvas = Color(0xFF0E0F12),
    ambientTop = Color(0x18E8684D),
    ambientRight = Color(0x1094A3B8),
    ambientBottom = Color(0x0EE8684D),
    glassTop = Color(0xFF17191E),
    glassMid = Color(0xFF15171C),
    glassBottom = Color(0xFF14161B),
    glassElevated = Color(0xFF1F2229),
    rimTop = Color(0xFF2B2F3A),
    rimBottom = Color(0xFF22252E),
    rimSoft = Color(0xFF252831),
    textPrimary = Color(0xFFF4F3EE),
    textSecondary = Color(0xFFA3A19B),
    textTertiary = Color(0xFF6E6D68),
    accent = Color(0xFFE8684D),
    accentSecondary = Color(0xFFF39782),
    accentSoft = Color(0x24E8684D),
    orbHighlight = Color(0xFFF69984),
    orbMid = Color(0xFFE8684D),
    orbDeep = Color(0xFFC84B31),
    green = Color(0xFF4ADE80),
    greenSoft = Color(0x204ADE80),
    blue = Color(0xFF7DD3FC),
    purple = Color(0xFFC4B5FD),
    rose = Color(0xFFFB7185),
    dockBg = Color(0xF516181D),
    sheetBg = Color(0xFF14161B),
    obsidianTop = Color(0xFF1E2128),
    obsidianBottom = Color(0xFF16181E),
    obsidianText = Color(0xFFF4F3EE),
    obsidianMuted = Color(0xFFA3A19B),
)

/**
 * 森屿青主题（Editorial Forest Dark：深林炭底 + 柔和青石卡面 + 翡翠青点缀）。
 */
private val EditorialForestDarkPalette = SogasoPalette(
    style = SogasoThemeStyle.OMOX_LIME,
    isDark = true,
    canvas = Color(0xFF0C1111),
    ambientTop = Color(0x182DD4BF),
    ambientRight = Color(0x1094A3B8),
    ambientBottom = Color(0x0E14B8A6),
    glassTop = Color(0xFF141C1C),
    glassMid = Color(0xFF121A1A),
    glassBottom = Color(0xFF111818),
    glassElevated = Color(0xFF1B2626),
    rimTop = Color(0xFF263535),
    rimBottom = Color(0xFF1E2B2B),
    rimSoft = Color(0xFF213030),
    textPrimary = Color(0xFFF0F5F4),
    textSecondary = Color(0xFF98ABA7),
    textTertiary = Color(0xFF617571),
    accent = Color(0xFF2DD4BF),
    accentSecondary = Color(0xFF6EE7B7),
    accentSoft = Color(0x222DD4BF),
    orbHighlight = Color(0xFF7CE8D8),
    orbMid = Color(0xFF2DD4BF),
    orbDeep = Color(0xFF0D9488),
    green = Color(0xFF34D399),
    greenSoft = Color(0x2034D399),
    blue = Color(0xFF38BDF8),
    purple = Color(0xFFA78BFA),
    rose = Color(0xFFFB7185),
    dockBg = Color(0xF5131B1B),
    sheetBg = Color(0xFF111818),
    obsidianTop = Color(0xFF192423),
    obsidianBottom = Color(0xFF121B1B),
    obsidianText = Color(0xFFF0F5F4),
    obsidianMuted = Color(0xFF98ABA7),
)

/**
 * 暖纸墨主题（默认 · Editorial Paper Light：暖宣纸底 + 纯白编辑卡片 + 1px 暖石描边 + 炭黑墨字 + 赤陶橙）。
 */
private val EditorialPaperLightPalette = SogasoPalette(
    style = SogasoThemeStyle.HEADTHING_PORCELAIN,
    isDark = false,
    canvas = Color(0xFFF7F6F2),
    ambientTop = Color(0x0FD95338),
    ambientRight = Color(0x0A8C8980),
    ambientBottom = Color(0x0AD95338),
    glassTop = Color(0xFFFFFFFF),
    glassMid = Color(0xFFFFFFFF),
    glassBottom = Color(0xFFFCFBF8),
    glassElevated = Color(0xFFF0EEE8),
    rimTop = Color(0xFFE7E4DC),
    rimBottom = Color(0xFFE2DFD6),
    rimSoft = Color(0xFFE6E3DB),
    textPrimary = Color(0xFF18181B),
    textSecondary = Color(0xFF5A5852),
    textTertiary = Color(0xFF8E8B82),
    accent = Color(0xFFD95338),
    accentSecondary = Color(0xFFE87A62),
    accentSoft = Color(0x16D95338),
    orbHighlight = Color(0xFFEA745B),
    orbMid = Color(0xFFD95338),
    orbDeep = Color(0xFFB93E25),
    green = Color(0xFF2F855A),
    greenSoft = Color(0x162F855A),
    blue = Color(0xFF2563EB),
    purple = Color(0xFF6D28D9),
    rose = Color(0xFFDC2626),
    dockBg = Color(0xFAFFFFFF),
    sheetBg = Color(0xFFFAF9F6),
    obsidianTop = Color(0xFF232220),
    obsidianBottom = Color(0xFF191817),
    obsidianText = Color(0xFFF8F7F4),
    obsidianMuted = Color(0xFFB5B2AA),
)

val LocalSogasoPalette = staticCompositionLocalOf { EditorialPaperLightPalette }

private val CjkLineHeightStyle = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Center,
    trim = LineHeightStyle.Trim.None,
)

private val DayTalkTypography = Typography(
    displaySmall = TextStyle(
        fontSize = 30.sp,
        lineHeight = 36.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.6).sp,
        fontFeatureSettings = "tnum",
        lineHeightStyle = CjkLineHeightStyle,
    ),
    titleLarge = TextStyle(
        fontSize = 23.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.3).sp,
        lineHeightStyle = CjkLineHeightStyle,
    ),
    titleMedium = TextStyle(
        fontSize = 15.5.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.1).sp,
        lineHeightStyle = CjkLineHeightStyle,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.5.sp,
        lineHeight = 23.sp,
        fontWeight = FontWeight.Normal,
        lineHeightStyle = CjkLineHeightStyle,
    ),
    bodySmall = TextStyle(
        fontSize = 12.5.sp,
        lineHeight = 18.5.sp,
        fontWeight = FontWeight.Normal,
        lineHeightStyle = CjkLineHeightStyle,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        lineHeightStyle = CjkLineHeightStyle,
    ),
)

fun paletteFor(style: SogasoThemeStyle): SogasoPalette = when (style) {
    SogasoThemeStyle.HEADTHING_PORCELAIN -> EditorialPaperLightPalette
    SogasoThemeStyle.GLYVA_AMBER -> EditorialCharcoalDarkPalette
    SogasoThemeStyle.OMOX_LIME -> EditorialForestDarkPalette
}

@Composable
fun DayTalkTheme(
    style: SogasoThemeStyle = SogasoThemeStyle.HEADTHING_PORCELAIN,
    content: @Composable () -> Unit,
) {
    val palette = paletteFor(style)
    val colorScheme = if (palette.isDark) {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = Color.White,
            primaryContainer = palette.accentSoft,
            onPrimaryContainer = palette.accentSecondary,
            secondary = palette.green,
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
            primary = palette.accent,
            onPrimary = Color.White,
            primaryContainer = palette.accentSoft,
            onPrimaryContainer = palette.accent,
            secondary = palette.green,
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
