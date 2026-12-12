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
 * 钛灰光学主题（对齐 Glyva 光学工业美学：中性冷石墨钛灰底 + 局部珊瑚橙光学光晕 + 白色方向性玻璃高光边）。
 */
private val GlyvaTitaniumOpticalPalette = SogasoPalette(
    style = SogasoThemeStyle.GLYVA_AMBER,
    isDark = true,
    canvas = Color(0xFF0E0E10),
    ambientTop = Color(0x40F26A4B),
    ambientRight = Color(0x24A8ABB5),
    ambientBottom = Color(0x20F26A4B),
    glassTop = Color(0xCC232328),
    glassMid = Color(0xC21A1A1E),
    glassBottom = Color(0xD9141417),
    glassElevated = Color(0xDB2A2A30),
    rimTop = Color(0x4DFFFFFF),
    rimBottom = Color(0x18FFFFFF),
    rimSoft = Color(0x24FFFFFF),
    textPrimary = Color(0xFFF6F6F8),
    textSecondary = Color(0xFFA9A9B2),
    textTertiary = Color(0xFF6F6F78),
    accent = Color(0xFFF26A4B),
    accentSecondary = Color(0xFFFF9A80),
    accentSoft = Color(0x2BF26A4B),
    orbHighlight = Color(0xFFFFBBA8),
    orbMid = Color(0xFFF26A4B),
    orbDeep = Color(0xFFD44729),
    green = Color(0xFF4ADE80),
    greenSoft = Color(0x244ADE80),
    blue = Color(0xFF7DD3FC),
    purple = Color(0xFFC4B5FD),
    rose = Color(0xFFFB7185),
    dockBg = Color(0xCC1B1B1F),
    sheetBg = Color(0xFF141418),
    obsidianTop = Color(0xE0282120),
    obsidianBottom = Color(0xEC151416),
    obsidianText = Color(0xFFF8F8FA),
    obsidianMuted = Color(0xFFB1ADB2),
)

/**
 * 曜石青光主题（冷石墨烟熏玻璃 + 翡翠青光学光晕）。
 */
private val ObsidianCyanOpticalPalette = SogasoPalette(
    style = SogasoThemeStyle.OMOX_LIME,
    isDark = true,
    canvas = Color(0xFF0B0E0F),
    ambientTop = Color(0x3634D399),
    ambientRight = Color(0x209CA8B2),
    ambientBottom = Color(0x1C14B8A6),
    glassTop = Color(0xCC1E2525),
    glassMid = Color(0xC2161C1D),
    glassBottom = Color(0xD9111617),
    glassElevated = Color(0xDB242E2E),
    rimTop = Color(0x47FFFFFF),
    rimBottom = Color(0x18FFFFFF),
    rimSoft = Color(0x22FFFFFF),
    textPrimary = Color(0xFFF2F7F6),
    textSecondary = Color(0xFF9EB0AC),
    textTertiary = Color(0xFF637672),
    accent = Color(0xFF2DD4BF),
    accentSecondary = Color(0xFF6EE7B7),
    accentSoft = Color(0x282DD4BF),
    orbHighlight = Color(0xFF99F6E4),
    orbMid = Color(0xFF2DD4BF),
    orbDeep = Color(0xFF0D9488),
    green = Color(0xFF34D399),
    greenSoft = Color(0x2434D399),
    blue = Color(0xFF38BDF8),
    purple = Color(0xFFA78BFA),
    rose = Color(0xFFFB7185),
    dockBg = Color(0xCC151C1D),
    sheetBg = Color(0xFF111718),
    obsidianTop = Color(0xE01B2725),
    obsidianBottom = Color(0xEC101716),
    obsidianText = Color(0xFFF3FAF8),
    obsidianMuted = Color(0xFF9BB4AE),
)

/**
 * 纯净浅白主题（冷银瓷白工作室质感 + 珊瑚光学点睛，日间户外极清可读）。
 */
private val CleanStudioLightPalette = SogasoPalette(
    style = SogasoThemeStyle.HEADTHING_PORCELAIN,
    isDark = false,
    canvas = Color(0xFFF1F2F5),
    ambientTop = Color(0x1EF26A4B),
    ambientRight = Color(0x1494A3B8),
    ambientBottom = Color(0x14F26A4B),
    glassTop = Color(0xF2FFFFFF),
    glassMid = Color(0xEBFAFBFD),
    glassBottom = Color(0xF5F6F7FA),
    glassElevated = Color(0xFFE9ECF2),
    rimTop = Color(0xFFFFFFFF),
    rimBottom = Color(0xFFDCE1EA),
    rimSoft = Color(0xFFE0E5EE),
    textPrimary = Color(0xFF141519),
    textSecondary = Color(0xFF565A66),
    textTertiary = Color(0xFF8B909E),
    accent = Color(0xFFE85A3A),
    accentSecondary = Color(0xFFF48469),
    accentSoft = Color(0x1AE85A3A),
    orbHighlight = Color(0xFFFFA58D),
    orbMid = Color(0xFFE85A3A),
    orbDeep = Color(0xFFC94124),
    green = Color(0xFF059669),
    greenSoft = Color(0x18059669),
    blue = Color(0xFF2563EB),
    purple = Color(0xFF7C3AED),
    rose = Color(0xFFE11D48),
    dockBg = Color(0xECFFFFFF),
    sheetBg = Color(0xFFF8F9FB),
    obsidianTop = Color(0xFF211F22),
    obsidianBottom = Color(0xFF141316),
    obsidianText = Color(0xFFF8F8FA),
    obsidianMuted = Color(0xFFA9A6AE),
)

val LocalSogasoPalette = staticCompositionLocalOf { GlyvaTitaniumOpticalPalette }

private val CjkLineHeightStyle = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Center,
    trim = LineHeightStyle.Trim.None,
)

private val DayTalkTypography = Typography(
    displaySmall = TextStyle(
        fontSize = 34.sp,
        lineHeight = 40.sp,
        fontWeight = FontWeight.Light,
        letterSpacing = (-0.8).sp,
        fontFeatureSettings = "tnum",
        lineHeightStyle = CjkLineHeightStyle,
    ),
    titleLarge = TextStyle(
        fontSize = 24.sp,
        lineHeight = 31.sp,
        fontWeight = FontWeight.Light,
        letterSpacing = (-0.4).sp,
        lineHeightStyle = CjkLineHeightStyle,
    ),
    titleMedium = TextStyle(
        fontSize = 15.5.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = (-0.1).sp,
        lineHeightStyle = CjkLineHeightStyle,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 22.5.sp,
        lineHeightStyle = CjkLineHeightStyle,
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 18.sp,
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
    SogasoThemeStyle.GLYVA_AMBER -> GlyvaTitaniumOpticalPalette
    SogasoThemeStyle.OMOX_LIME -> ObsidianCyanOpticalPalette
    SogasoThemeStyle.HEADTHING_PORCELAIN -> CleanStudioLightPalette
}

@Composable
fun DayTalkTheme(
    style: SogasoThemeStyle = SogasoThemeStyle.GLYVA_AMBER,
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
