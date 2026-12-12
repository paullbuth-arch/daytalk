package com.daytalk.app.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.daytalk.app.R
import com.daytalk.app.ui.theme.LocalSogasoPalette
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 保留 5×7 映射表以兼容既有单元测试；实际渲染全面采用下方 7×11 高精微点阵（Nothing / Glyva 光学圆点质感）。
 */
object DotMatrixGlyphs {
    val map: Map<Char, List<String>> = mapOf(
        '0' to listOf("01110", "10001", "10011", "10101", "11001", "10001", "01110"),
        '1' to listOf("00100", "01100", "00100", "00100", "00100", "00100", "01110"),
        '2' to listOf("01110", "10001", "00001", "00110", "01000", "10000", "11111"),
        '3' to listOf("11110", "00001", "00001", "01110", "00001", "00001", "11110"),
        '4' to listOf("00010", "00110", "01010", "10010", "11111", "00010", "00010"),
        '5' to listOf("11111", "10000", "11110", "00001", "00001", "10001", "01110"),
        '6' to listOf("01110", "10000", "11110", "10001", "10001", "10001", "01110"),
        '7' to listOf("11111", "00001", "00010", "00100", "01000", "01000", "01000"),
        '8' to listOf("01110", "10001", "10001", "01110", "10001", "10001", "01110"),
        '9' to listOf("01110", "10001", "10001", "01111", "00001", "00010", "01100"),
        '%' to listOf("11001", "11010", "00100", "00100", "00100", "01011", "10011"),
        ':' to listOf("00000", "00100", "00100", "00000", "00100", "00100", "00000"),
        '/' to listOf("00001", "00010", "00010", "00100", "01000", "01000", "10000"),
        '.' to listOf("00000", "00000", "00000", "00000", "00000", "01100", "01100"),
    )

    fun dotCountFor(text: String): Int =
        text.sumOf { ch -> map[ch]?.sumOf { row -> row.count { it == '1' } } ?: 0 }
}

/**
 * 6×9 高精圆润光学微点阵字形表（对齐 Glyva 极细工业数字美学，告别粗糙 5×7 闹钟感）。
 */
object PrecisionDotMatrixGlyphs {
    val map: Map<Char, List<String>> = mapOf(
        '0' to listOf(
            "011110",
            "100001",
            "100001",
            "100001",
            "100001",
            "100001",
            "100001",
            "100001",
            "011110",
        ),
        '1' to listOf(
            "001100",
            "010100",
            "000100",
            "000100",
            "000100",
            "000100",
            "000100",
            "000100",
            "001110",
        ),
        '2' to listOf(
            "011110",
            "100001",
            "000001",
            "000001",
            "001110",
            "010000",
            "100000",
            "100000",
            "111111",
        ),
        '3' to listOf(
            "011110",
            "100001",
            "000001",
            "000001",
            "001110",
            "000001",
            "000001",
            "100001",
            "011110",
        ),
        '4' to listOf(
            "000010",
            "000110",
            "001010",
            "010010",
            "100010",
            "111111",
            "000010",
            "000010",
            "000010",
        ),
        '5' to listOf(
            "111111",
            "100000",
            "100000",
            "111110",
            "000001",
            "000001",
            "000001",
            "100001",
            "011110",
        ),
        '6' to listOf(
            "011110",
            "100001",
            "100000",
            "100000",
            "111110",
            "100001",
            "100001",
            "100001",
            "011110",
        ),
        '7' to listOf(
            "111111",
            "000001",
            "000010",
            "000100",
            "000100",
            "001000",
            "001000",
            "001000",
            "001000",
        ),
        '8' to listOf(
            "011110",
            "100001",
            "100001",
            "100001",
            "011110",
            "100001",
            "100001",
            "100001",
            "011110",
        ),
        '9' to listOf(
            "011110",
            "100001",
            "100001",
            "100001",
            "011111",
            "000001",
            "000001",
            "100001",
            "011110",
        ),
        '%' to listOf(
            "110001",
            "110010",
            "000010",
            "000100",
            "001000",
            "010000",
            "010011",
            "100011",
            "000000",
        ),
        ':' to listOf(
            "0000",
            "0000",
            "0110",
            "0110",
            "0000",
            "0110",
            "0110",
            "0000",
            "0000",
        ),
        '.' to listOf(
            "000",
            "000",
            "000",
            "000",
            "000",
            "000",
            "000",
            "110",
            "110",
        ),
        '-' to listOf(
            "0000",
            "0000",
            "0000",
            "0000",
            "1111",
            "0000",
            "0000",
            "0000",
            "0000",
        ),
        '/' to listOf(
            "00001",
            "00001",
            "00010",
            "00010",
            "00100",
            "01000",
            "01000",
            "10000",
            "10000",
        ),
    )

    fun dotCountFor(text: String): Int =
        text.sumOf { ch -> map[ch]?.sumOf { row -> row.count { it == '1' } } ?: 0 }
}

/**
 * 现代高精光学微点阵数字组件（仅用于核心大指标：今日已录分钟、句数、百分比、事件数）。
 * 含极淡光学圆点辉光层，呈现 Glyva / Nothing OLED 微点阵质感。
 */
@Composable
fun DotMatrixText(
    text: String,
    dotSize: Dp = 3.2.dp,
    color: Color = LocalSogasoPalette.current.textPrimary,
    withOpticalGlow: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val gapFactor = 1.38f
    val charGapCols = 1.4f
    val isDark = LocalSogasoPalette.current.isDark

    val totalUnits = remember(text) {
        if (text.isEmpty()) {
            1f
        } else {
            var cols = 0f
            text.forEachIndexed { idx, ch ->
                val g = PrecisionDotMatrixGlyphs.map[ch]
                cols += (g?.firstOrNull()?.length ?: 3).toFloat()
                if (idx < text.lastIndex) cols += charGapCols
            }
            cols
        }
    }
    val widthDp = dotSize * (totalUnits * gapFactor)
    val heightDp = dotSize * (9f * gapFactor)

    Canvas(modifier = modifier.width(widthDp).height(heightDp)) {
        val dPx = dotSize.toPx()
        val pitch = dPx * gapFactor
        val radius = dPx * 0.47f
        val glowRadius = dPx * 0.92f
        val glowColor = color.copy(alpha = if (isDark) 0.16f else 0.06f)
        var xOffset = 0f

        for (ch in text) {
            val glyph = PrecisionDotMatrixGlyphs.map[ch]
            if (glyph == null) {
                xOffset += pitch * 3f
                continue
            }
            val cols = glyph.first().length
            for (row in glyph.indices) {
                val bits = glyph[row]
                for (col in 0 until cols) {
                    if (bits[col] == '1') {
                        val center = Offset(xOffset + col * pitch + radius, row * pitch + radius)
                        if (withOpticalGlow) {
                            drawCircle(color = glowColor, radius = glowRadius, center = center)
                        }
                        drawCircle(color = color, radius = radius, center = center)
                    }
                }
            }
            xOffset += (cols + charGapCols) * pitch
        }
    }
}

/**
 * 轻细现代等宽数字/标签读数（用于中文短词、时间或次级指标，与微点阵形成优雅层级对比）。
 */
@Composable
fun ModernMetricText(
    text: String,
    fontSize: TextUnit = 28.sp,
    color: Color = LocalSogasoPalette.current.textPrimary,
    fontWeight: FontWeight = FontWeight.Light,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        color = color,
        fontSize = fontSize,
        lineHeight = fontSize * 1.12f,
        fontWeight = fontWeight,
        letterSpacing = (-0.6).sp,
        style = MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum"),
        modifier = modifier,
    )
}

/**
 * 钛灰光学工作室背景层（AGSL 防色带暗场 + 专属 24H 钛灰声学时光透镜 3D 微距底图 + 收音实时呼吸光晕）。
 */
@Composable
fun SogasoAtmosphericBackground(
    showHeroBackdrop: Boolean = false,
    isRecordingSpeech: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    val pulseAlpha = if (isRecordingSpeech) {
        val infinite = rememberInfiniteTransition(label = "lensPulse")
        val a by infinite.animateFloat(
            initialValue = 0.14f,
            targetValue = 0.34f,
            animationSpec = infiniteRepeatable(tween(1800, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "lensPulseAlpha",
        )
        a
    } else {
        0.0f
    }

    val ambientBrush = remember(p.canvas, p.accent, p.isDark) {
        GlyvaShaders.opticalAmbientBrush(
            baseColor = p.canvas,
            accentColor = p.accent,
            silverColor = Color(0xFFB4B6C0),
            isDark = p.isDark,
            glowCenterX = 0.62f,
            glowCenterY = 0.27f,
            glowIntensity = if (p.isDark) 0.85f else 0.35f,
        )
    }

    Box(modifier = modifier.fillMaxSize().background(ambientBrush)) {
        if (showHeroBackdrop && p.isDark) {
            Image(
                painter = painterResource(id = R.drawable.bg_glyva_acoustic_hero),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
                modifier = Modifier.fillMaxSize(),
            )
            // 底部平滑融入画布，确保下半屏中文阅读区零干扰
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color.Transparent,
                            0.46f to Color.Transparent,
                            0.70f to p.canvas.copy(alpha = 0.78f),
                            0.88f to p.canvas.copy(alpha = 0.96f),
                            1.0f to p.canvas,
                        ),
                    ),
            )
            // 收音说话时，在 24H 声学透镜中心叠加柔和珊瑚呼吸光学脉动（静默时零重绘零耗电）
            if (pulseAlpha > 0.01f) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val center = Offset(size.width * 0.62f, size.height * 0.275f)
                    val radius = size.width * 0.42f
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(p.accent.copy(alpha = pulseAlpha), Color.Transparent),
                            center = center,
                            radius = radius,
                        ),
                        radius = radius,
                        center = center,
                    )
                }
            }
        }
    }
}

/**
 * Glyva 光学烟熏玻璃卡片：
 * - 支持方向性白色镜面高光描边（左上亮、右下微反光，复刻折射玻璃物理质感）；
 * - 支持角光辉光溢出（AGSL `specularGlassBrush`，如右下白光束 / 底部珊瑚分析辉光）；
 * - 在中文长文区域自动保持高对比不透明度，阅读舒适不晃眼。
 */
@Composable
fun LiquidGlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 22.dp,
    obsidianContrast: Boolean = false,
    highlightedBorder: Boolean = false,
    translucentHero: Boolean = false,
    cornerGlowColor: Color? = null,
    cornerGlowX: Float = 0.85f,
    cornerGlowY: Float = 0.88f,
    cornerGlowStrength: Float = 0f,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val p = LocalSogasoPalette.current
    val shape = RoundedCornerShape(cornerRadius)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && onClick != null) 0.985f else 1f,
        label = "cardScale",
    )

    val topCol = when {
        obsidianContrast -> p.obsidianTop
        translucentHero && p.isDark -> Color(0x7026262C)
        else -> p.glassTop
    }
    val botCol = when {
        obsidianContrast -> p.obsidianBottom
        translucentHero && p.isDark -> Color(0x8C151519)
        else -> p.glassBottom
    }

    val bgBrush = remember(topCol, botCol, cornerGlowColor, cornerGlowX, cornerGlowY, cornerGlowStrength) {
        if (cornerGlowColor != null && cornerGlowStrength > 0.001f) {
            GlyvaShaders.specularGlassBrush(
                topColor = topCol,
                bottomColor = botCol,
                glowColor = cornerGlowColor,
                glowX = cornerGlowX,
                glowY = cornerGlowY,
                glowStrength = cornerGlowStrength,
            )
        } else {
            Brush.verticalGradient(listOf(topCol, botCol))
        }
    }

    val borderBrush = when {
        highlightedBorder -> Brush.linearGradient(
            listOf(p.accentSecondary.copy(alpha = 0.80f), p.accent.copy(alpha = 0.35f), p.rimTop.copy(alpha = 0.45f)),
        )
        p.isDark -> Brush.linearGradient(
            listOf(p.rimTop, p.rimBottom, p.rimSoft),
        )
        else -> Brush.linearGradient(listOf(p.rimTop, p.rimBottom))
    }

    Box(
        modifier = modifier
            .scale(scale)
            .clip(shape)
            .background(bgBrush)
            .border(1.dp, borderBrush, shape)
            .then(
                if (onClick != null) {
                    Modifier.clickable(interactionSource = interaction, indication = null, onClick = onClick)
                } else {
                    Modifier
                },
            ),
        content = content,
    )
}

/**
 * Glyva 图 3 标志性液态珊瑚玻璃主按钮（`Register event` 质感：珊瑚发光核心 + 左上/右下白色磨砂镜面高光 + 外溢柔光）。
 */
@Composable
fun GlyvaLiquidCoralButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    val p = LocalSogasoPalette.current
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(targetValue = if (pressed && enabled) 0.975f else 1f, label = "coralBtn")

    val ctaBrush = remember(p.accent, p.orbDeep, p.orbHighlight) {
        GlyvaShaders.liquidCoralCtaBrush(
            coreColor = p.accent,
            deepColor = p.orbDeep,
            highlightColor = p.orbHighlight,
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .scale(scale)
            .drawBehind {
                if (enabled) {
                    // 按钮下方柔和珊瑚光学光晕外溢
                    drawRoundRect(
                        brush = Brush.radialGradient(
                            colors = listOf(p.accent.copy(alpha = 0.36f), Color.Transparent),
                            center = Offset(size.width * 0.5f, size.height * 0.65f),
                            radius = size.width * 0.55f,
                        ),
                        topLeft = Offset(-6.dp.toPx(), 2.dp.toPx()),
                        size = Size(size.width + 12.dp.toPx(), size.height + 14.dp.toPx()),
                        cornerRadius = CornerRadius(999f, 999f),
                    )
                }
            }
            .height(50.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(if (enabled) ctaBrush else Brush.horizontalGradient(listOf(p.glassElevated, p.glassElevated)))
            .border(
                width = 1.dp,
                brush = Brush.linearGradient(
                    listOf(
                        Color.White.copy(alpha = if (enabled) 0.62f else 0.14f),
                        p.accentSecondary.copy(alpha = if (enabled) 0.35f else 0.08f),
                        Color.White.copy(alpha = if (enabled) 0.44f else 0.12f),
                    ),
                ),
                shape = RoundedCornerShape(999.dp),
            )
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
            ) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 20.dp),
        ) {
            if (leadingIcon != null) leadingIcon()
            Text(
                text = text,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                color = if (enabled) Color.White else p.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Glyva 图 1/3 顶部悬浮圆形毛玻璃镜片按钮（带可选珊瑚小红点角标）。
 */
@Composable
fun GlyvaGlassIconButton(
    onClick: () -> Unit,
    badgeCount: Int = 0,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val p = LocalSogasoPalette.current
    Box(modifier = modifier.size(42.dp)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(CircleShape)
                .background(
                    Brush.verticalGradient(
                        listOf(
                            if (p.isDark) Color(0x6B2C2C32) else Color(0xEBFFFFFF),
                            if (p.isDark) Color(0x8018181C) else Color(0xE0F2F3F7),
                        ),
                    ),
                )
                .border(
                    1.dp,
                    Brush.linearGradient(listOf(p.rimTop, p.rimBottom, p.rimSoft)),
                    CircleShape,
                )
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
            content = content,
        )
        if (badgeCount > 0) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .clip(CircleShape)
                    .background(p.accent)
                    .padding(horizontal = 4.5.dp, vertical = 1.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (badgeCount > 99) "99" else "%02d".format(badgeCount),
                    fontSize = 9.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
            }
        }
    }
}

/**
 * Glyva 图 1 细玻璃状态胶囊（如 `• 省电守候 · 蓝牙麦` / `• 稳定`）。
 */
@Composable
fun GlyvaStatusPill(
    text: String,
    dotColor: Color,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (p.isDark) Color(0x6E1E1E24) else Color(0xE8FFFFFF))
            .border(1.dp, Brush.linearGradient(listOf(p.rimTop.copy(alpha = 0.55f), p.rimSoft)), RoundedCornerShape(999.dp))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 10.dp, vertical = 4.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = text,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Normal,
            color = p.textPrimary.copy(alpha = 0.92f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Glyva 图 1 & 图 3 标志性多轨极细声波频谱柱（18 根极细白/珊瑚双色竖条 + 底部毫米微刻度）。
 */
@Composable
fun GlyvaMultiTrackEqualizer(
    values: List<Float>,
    liveRms: Float = 0f,
    isLive: Boolean = false,
    framed: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    val smoothRms by animateFloatAsState(
        targetValue = if (!isLive) 0f else (liveRms * 15f).coerceIn(0.12f, 1f),
        animationSpec = tween(110),
        label = "eqRms",
    )

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(if (framed) 88.dp else 44.dp),
    ) {
        val barCount = 17
        val padH = if (framed) 14.dp.toPx() else 2.dp.toPx()
        val topPad = if (framed) 10.dp.toPx() else 2.dp.toPx()
        val rulerY = size.height - 5.dp.toPx()
        val usableH = (rulerY - topPad - 5.dp.toPx()).coerceAtLeast(10f)
        val innerW = (size.width - padH * 2f).coerceAtLeast(20f)

        if (framed) {
            // 图 3 中央极细玻璃框 + 4 枚微角点
            drawRect(
                color = p.rimSoft,
                topLeft = Offset(padH - 6.dp.toPx(), topPad - 4.dp.toPx()),
                size = Size(innerW + 12.dp.toPx(), usableH + 8.dp.toPx()),
                style = Stroke(width = 0.8.dp.toPx()),
            )
            val corners = listOf(
                Offset(padH - 6.dp.toPx(), topPad - 4.dp.toPx()),
                Offset(size.width - padH + 6.dp.toPx(), topPad - 4.dp.toPx()),
                Offset(padH - 6.dp.toPx(), topPad + usableH + 4.dp.toPx()),
                Offset(size.width - padH + 6.dp.toPx(), topPad + usableH + 4.dp.toPx()),
            )
            corners.forEach { drawCircle(color = p.textPrimary.copy(alpha = 0.85f), radius = 1.8.dp.toPx(), center = it) }
        }

        val maxV = values.maxOrNull()?.coerceAtLeast(1f) ?: 1f
        val step = innerW / (barCount - 1).coerceAtLeast(1)
        val barW = 1.7.dp.toPx()

        for (i in 0 until barCount) {
            val x = padH + i * step
            val sampleFrac = if (values.isNotEmpty()) {
                val idx = (i * values.size / barCount).coerceIn(0, values.lastIndex)
                (values[idx] / maxV).coerceIn(0.14f, 1f)
            } else {
                0.22f + 0.38f * abs(sin((i + 1) * 0.72)).toFloat()
            }
            val waveMod = 0.35f + 0.65f * abs(sin((i + 2) * 0.63)).toFloat()
            val norm = if (isLive) {
                (sampleFrac * 0.40f + smoothRms * waveMod * 0.75f).coerceIn(0.16f, 1f)
            } else {
                sampleFrac.coerceIn(0.16f, 0.92f)
            }

            // 居中悬浮微柱（图 1/3 的标志性高低错落竖线）
            val h = usableH * norm
            val midOffset = (sin(i * 1.15) * usableH * 0.12).toFloat()
            val yTop = (topPad + (usableH - h) * 0.5f + midOffset).coerceIn(topPad, rulerY - 8.dp.toPx())
            val yBot = (yTop + h).coerceAtMost(rulerY - 4.dp.toPx())

            val isCoralHighlight = (i % 4 == 1 || i % 5 == 3) && (norm > 0.30f || isLive)
            val isBrightWhite = i == barCount - 2 || (isLive && norm > 0.72f)
            val barColor = when {
                isCoralHighlight -> p.accent
                isBrightWhite -> p.textPrimary
                else -> p.textSecondary.copy(alpha = 0.52f)
            }

            if (isCoralHighlight) {
                drawLine(
                    color = p.accent.copy(alpha = 0.24f),
                    start = Offset(x, yTop),
                    end = Offset(x, yBot),
                    strokeWidth = barW * 2.6f,
                    cap = StrokeCap.Round,
                )
            }
            drawLine(
                color = barColor,
                start = Offset(x, yTop),
                end = Offset(x, yBot),
                strokeWidth = barW,
                cap = StrokeCap.Round,
            )
        }

        // 底部极细毫米刻度尺
        val ticks = 34
        for (t in 0..ticks) {
            val tx = padH + (t.toFloat() / ticks) * innerW
            val th = if (t % 5 == 0) 4.dp.toPx() else 2.2.dp.toPx()
            drawLine(
                color = p.textTertiary.copy(alpha = if (t % 5 == 0) 0.45f else 0.25f),
                start = Offset(tx, size.height),
                end = Offset(tx, size.height - th),
                strokeWidth = 0.8.dp.toPx(),
            )
        }
    }
}

/**
 * Glyva 图 1 & 图 4 发光声波折线图（极细 1.6dp 珊瑚→白渐变线条 + 下方柔和渐隐辉光 + 垂直虚线 + 发光圆环锚点）。
 */
@Composable
fun LuminousAcousticCurve(
    values: List<Float>,
    selectedIndex: Int,
    onSelectIndex: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    val safeValues = if (values.size >= 2) values else listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f)
    val sel = selectedIndex.coerceIn(0, safeValues.lastIndex)

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(94.dp)
            .pointerInput(safeValues.size) {
                detectTapGestures { offset ->
                    val frac = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    val idx = (frac * (safeValues.size - 1) + 0.5f).toInt().coerceIn(0, safeValues.lastIndex)
                    onSelectIndex(idx)
                }
            },
    ) {
        val padX = 10.dp.toPx()
        val topY = 16.dp.toPx()
        val botY = size.height - 10.dp.toPx()
        val maxRaw = safeValues.maxOrNull() ?: 0f
        val isQuietDay = maxRaw <= 0.001f
        val maxVal = maxRaw.coerceAtLeast(1f)

        val pts = safeValues.mapIndexed { i, v ->
            val x = padX + (i.toFloat() / (safeValues.size - 1)) * (size.width - padX * 2f)
            val norm = if (isQuietDay) {
                // 安静日保留极轻平滑波形基线，保持光学美学呼吸感
                0.18f + 0.08f * sin(i * 1.1).toFloat()
            } else {
                (v / maxVal).coerceIn(0.10f, 1f)
            }
            val y = botY - norm * (botY - topY)
            Offset(x, y)
        }

        val curvePath = Path().apply {
            moveTo(pts[0].x, pts[0].y)
            for (i in 0 until pts.lastIndex) {
                val c0 = pts[i]
                val c1 = pts[i + 1]
                val mx = (c0.x + c1.x) / 2f
                cubicTo(mx, c0.y, mx, c1.y, c1.x, c1.y)
            }
        }

        val fillPath = Path().apply {
            addPath(curvePath)
            lineTo(pts.last().x, botY)
            lineTo(pts.first().x, botY)
            close()
        }

        // 折线下方极柔珊瑚体积光渐隐
        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(p.accent.copy(alpha = if (p.isDark) 0.24f else 0.14f), Color.Transparent),
                startY = topY,
                endY = botY,
            ),
        )

        // 外层柔和珊瑚晕染描边
        drawPath(
            path = curvePath,
            brush = Brush.horizontalGradient(listOf(p.accent.copy(alpha = 0.28f), p.accent.copy(alpha = 0.42f), Color.White.copy(alpha = 0.22f))),
            style = Stroke(width = 4.5.dp.toPx(), cap = StrokeCap.Round),
        )

        // 核心极细 1.6dp 珊瑚→星白发光曲线
        drawPath(
            path = curvePath,
            brush = Brush.horizontalGradient(
                listOf(
                    p.accent.copy(alpha = 0.72f),
                    p.accentSecondary,
                    if (p.isDark) Color(0xFFEBEBF0) else p.accent,
                ),
            ),
            style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round),
        )

        // 选中峰值垂直虚线标尺 + 光学圆环聚焦点
        val focus = pts[sel]
        drawLine(
            color = if (p.isDark) Color.White.copy(alpha = 0.34f) else p.accent.copy(alpha = 0.35f),
            start = Offset(focus.x, focus.y + 8.dp.toPx()),
            end = Offset(focus.x, botY),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 6f), 0f),
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(p.accent.copy(alpha = 0.34f), Color.Transparent),
                center = focus,
                radius = 16.dp.toPx(),
            ),
            radius = 16.dp.toPx(),
            center = focus,
        )
        drawCircle(
            color = if (p.isDark) Color.White.copy(alpha = 0.65f) else p.accent.copy(alpha = 0.65f),
            radius = 7.5.dp.toPx(),
            center = focus,
            style = Stroke(width = 1.dp.toPx()),
        )
        drawCircle(color = if (p.isDark) Color.White else p.accent, radius = 2.6.dp.toPx(), center = focus)
    }
}

/**
 * Glyva 图 1/3/4 左下角 1/4 点阵雷达扇区卡（`Today's range` 风格）。
 */
@Composable
fun GlyvaQuarterRadarCard(
    title: String,
    primaryMetric: String,
    secondaryMetric: String,
    unitLabel: String,
    progress: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    val clamped = progress.coerceIn(0.08f, 1f)

    LiquidGlassCard(
        modifier = modifier.height(142.dp),
        cornerRadius = 24.dp,
        translucentHero = true,
        cornerGlowColor = p.accent,
        cornerGlowX = 0.86f,
        cornerGlowY = 0.88f,
        cornerGlowStrength = if (p.isDark) 0.24f else 0.08f,
        onClick = onClick,
    ) {
        // 右下 1/4 点阵圆弧与温暖珊瑚扇区微仪器
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width * 1.02f, size.height * 1.04f)
            val rad = size.minDimension * 0.68f

            // 温暖珊瑚半透明扇区
            val sweep = 90f * clamped
            drawArc(
                brush = Brush.radialGradient(
                    colors = listOf(p.accent.copy(alpha = 0.30f), p.accent.copy(alpha = 0.05f)),
                    center = center,
                    radius = rad,
                ),
                startAngle = 180f,
                sweepAngle = sweep,
                useCenter = true,
                topLeft = Offset(center.x - rad, center.y - rad),
                size = Size(rad * 2f, rad * 2f),
            )

            // 精密点阵 1/4 弧线（26 个圆微点）
            val dots = 24
            for (i in 0..dots) {
                val deg = 180.0 + 90.0 * (i.toDouble() / dots)
                val radAngle = deg * PI / 180.0
                val pt = Offset(
                    x = center.x + (cos(radAngle) * rad).toFloat(),
                    y = center.y + (sin(radAngle) * rad).toFloat(),
                )
                val active = (i.toFloat() / dots) <= clamped
                drawCircle(
                    color = if (active) p.accentSecondary.copy(alpha = 0.85f) else p.textTertiary.copy(alpha = 0.35f),
                    radius = 1.05.dp.toPx(),
                    center = pt,
                )
            }

            // 弧线外单枚发光珊瑚指示点（图 1/3/4 标志性小红点）
            val indAngle = (180.0 + 90.0 * (clamped * 0.72 + 0.16)) * PI / 180.0
            val indPt = Offset(
                x = center.x + (cos(indAngle) * (rad + 12.dp.toPx())).toFloat(),
                y = center.y + (sin(indAngle) * (rad + 12.dp.toPx())).toFloat(),
            )
            drawCircle(color = p.accent.copy(alpha = 0.32f), radius = 6.dp.toPx(), center = indPt)
            drawCircle(color = p.accent, radius = 2.8.dp.toPx(), center = indPt)
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = title,
                fontSize = 12.sp,
                fontWeight = FontWeight.Light,
                color = p.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                DotMatrixText(text = primaryMetric, dotSize = 2.6.dp, color = p.textPrimary)
                DotMatrixText(text = secondaryMetric, dotSize = 2.6.dp, color = p.textPrimary.copy(alpha = 0.86f))
            }
            Box(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = unitLabel,
                    fontSize = 10.5.sp,
                    color = p.textSecondary.copy(alpha = 0.82f),
                    modifier = Modifier.align(Alignment.BottomEnd),
                )
            }
        }
    }
}

/**
 * Glyva 图 1/3/4 右下角白光束毫米刻度尺卡（`Time in range 90%` 风格）。
 */
@Composable
fun GlyvaLuminousRulerCard(
    title: String,
    percentText: String,
    subtitle: String,
    ratio: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    val pos = ratio.coerceIn(0.12f, 0.90f)

    LiquidGlassCard(
        modifier = modifier.height(142.dp),
        cornerRadius = 24.dp,
        translucentHero = true,
        cornerGlowColor = if (p.isDark) Color.White else p.accent,
        cornerGlowX = pos,
        cornerGlowY = 0.84f,
        cornerGlowStrength = if (p.isDark) 0.28f else 0.12f,
        onClick = onClick,
    ) {
        // 底部毫米刻度尺 + 标志性纯白发光双竖条光束
        Canvas(modifier = Modifier.fillMaxSize()) {
            val padX = 14.dp.toPx()
            val innerW = (size.width - padX * 2f).coerceAtLeast(10f)
            val baseY = size.height - 14.dp.toPx()
            val ticks = 28
            for (i in 0..ticks) {
                val tx = padX + (i.toFloat() / ticks) * innerW
                val th = if (i % 7 == 0) 8.dp.toPx() else 4.5.dp.toPx()
                drawLine(
                    color = p.textTertiary.copy(alpha = if (i % 7 == 0) 0.52f else 0.28f),
                    start = Offset(tx, baseY),
                    end = Offset(tx, baseY - th),
                    strokeWidth = 0.9.dp.toPx(),
                )
            }

            val beamX = padX + pos * innerW
            val beamCenter = Offset(beamX, baseY - 12.dp.toPx())
            val beamColor = if (p.isDark) Color.White else p.accent

            // 强烈光学柔白外溢辉光（图 4 右下卡片灵魂）
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(beamColor.copy(alpha = 0.58f), beamColor.copy(alpha = 0.12f), Color.Transparent),
                    center = beamCenter,
                    radius = 30.dp.toPx(),
                ),
                radius = 30.dp.toPx(),
                center = beamCenter,
            )
            // 双光束竖针
            drawLine(
                color = beamColor,
                start = Offset(beamX - 2.4.dp.toPx(), baseY + 1.dp.toPx()),
                end = Offset(beamX - 2.4.dp.toPx(), baseY - 22.dp.toPx()),
                strokeWidth = 2.2.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawLine(
                color = beamColor.copy(alpha = 0.82f),
                start = Offset(beamX + 2.4.dp.toPx(), baseY + 1.dp.toPx()),
                end = Offset(beamX + 2.4.dp.toPx(), baseY - 18.dp.toPx()),
                strokeWidth = 1.6.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = title,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Light,
                    color = p.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                DotMatrixText(text = percentText, dotSize = 2.9.dp, color = p.textPrimary)
            }
            Text(
                text = subtitle,
                fontSize = 10.5.sp,
                color = p.textSecondary.copy(alpha = 0.82f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(bottom = 18.dp),
            )
        }
    }
}

/**
 * 保留平滑圆弧进度环（兼容既有调用点）。
 */
@Composable
fun DottedRadialGauge(
    progress: Float,
    modifier: Modifier = Modifier.size(46.dp),
) {
    val p = LocalSogasoPalette.current
    val clamped = progress.coerceIn(0f, 1f)
    Canvas(modifier = modifier) {
        val strokeW = 3.5.dp.toPx()
        val inset = strokeW / 2f + 2.dp.toPx()
        val arcSize = Size(size.width - inset * 2f, size.height - inset * 2f)
        val topLeft = Offset(inset, inset)
        drawArc(
            color = p.rimSoft,
            startAngle = 140f,
            sweepAngle = 260f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokeW, cap = StrokeCap.Round),
        )
        if (clamped > 0.01f) {
            drawArc(
                brush = Brush.sweepGradient(listOf(p.accent, p.accentSecondary)),
                startAngle = 140f,
                sweepAngle = 260f * clamped,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeW, cap = StrokeCap.Round),
            )
        }
    }
}

/**
 * 现代实时声波电平条（保留别名，升级为 Glyva 珊瑚/白微距质感）。
 */
@Composable
fun LiveAudioLevelMeter(
    rms: Float,
    isActive: Boolean,
    onDarkSurface: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    val smoothLevel by animateFloatAsState(
        targetValue = if (!isActive) 0f else (rms * 14f).coerceIn(0.08f, 1f),
        animationSpec = tween(durationMillis = 120),
        label = "rmsBar",
    )
    val baseColor = if (onDarkSurface) Color.White.copy(alpha = 0.20f) else p.rimSoft
    val activeColor = if (smoothLevel > 0.30f) p.accent else p.textPrimary.copy(alpha = 0.85f)

    Canvas(modifier = modifier.fillMaxWidth().height(16.dp)) {
        val bars = 20
        val gap = 3.5.dp.toPx()
        val barW = ((size.width - gap * (bars - 1)) / bars).coerceAtLeast(1.8f)
        for (i in 0 until bars) {
            val waveShape = 0.40f + 0.60f * abs(sin((i + 1) * 0.58)).toFloat()
            val hFrac = if (isActive) (0.16f + smoothLevel * waveShape * 0.84f).coerceIn(0.16f, 1f) else 0.14f
            val barH = size.height * hFrac
            val x = i * (barW + gap)
            val y = (size.height - barH) / 2f
            drawRoundRect(
                color = if (isActive && hFrac > 0.24f) activeColor else baseColor,
                topLeft = Offset(x, y),
                size = Size(barW, barH),
                cornerRadius = CornerRadius(barW / 2f, barW / 2f),
            )
        }
    }
}

/**
 * 细线光学进度条。
 */
@Composable
fun MicroRulerScale(
    highlightRatio: Float = 1.0f,
    onDarkSurface: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    val track = if (onDarkSurface) Color.White.copy(alpha = 0.16f) else p.rimSoft
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(4.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(track),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(highlightRatio.coerceIn(0.04f, 1f))
                .height(4.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(Brush.horizontalGradient(listOf(p.accent, p.accentSecondary))),
        )
    }
}

/**
 * Glyva 图 3 标志性高亮胶囊选择条（选中项纯白亮底黑字，未选中项透明细白描边玻璃胶囊，如 `Breakfast / Lunch / Dinner`）。
 */
@Composable
fun SogasoTriModePill(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(999.dp))
            .background(if (p.isDark) Color(0x661C1C22) else p.glassElevated)
            .border(1.dp, Brush.linearGradient(listOf(p.rimTop.copy(alpha = 0.55f), p.rimSoft)), RoundedCornerShape(999.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEachIndexed { idx, label ->
            val selected = idx == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(999.dp))
                    .background(
                        when {
                            selected && p.isDark -> Color(0xFFF6F6F8)
                            selected -> p.accent
                            else -> Color.Transparent
                        },
                    )
                    .clickable { onSelect(idx) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = when {
                        selected && p.isDark -> Color(0xFF141418)
                        selected -> Color.White
                        else -> p.textSecondary
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Glyva 图 3 横向独立玻璃胶囊筛选行（选中纯白胶囊 + 未选中细白描边玻璃胶囊）。
 */
@Composable
fun GlyvaCapsuleTabRow(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEachIndexed { idx, label ->
            val selected = idx == selectedIndex
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(
                        when {
                            selected && p.isDark -> Color(0xFFF6F6F8)
                            selected -> p.accent
                            p.isDark -> Color(0x4D23232A)
                            else -> Color.White
                        },
                    )
                    .border(
                        1.dp,
                        if (selected) Color.Transparent else p.rimSoft,
                        RoundedCornerShape(999.dp),
                    )
                    .clickable { onSelect(idx) }
                    .padding(horizontal = 15.dp, vertical = 7.dp),
            ) {
                Text(
                    text = label,
                    fontSize = 12.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = when {
                        selected && p.isDark -> Color(0xFF141418)
                        selected -> Color.White
                        else -> p.textSecondary
                    },
                )
            }
        }
    }
}

/**
 * Glyva 图 4 标志性 5 环光学玻璃悬浮底栏：
 * - 外框为极细顶部高光烟熏玻璃胶囊；
 * - 内嵌 5 枚紧贴排列的圆形玻璃镜片；
 * - 选中镜片泛起标志性柔白内发光；
 * - 中央为透光珊瑚光学核心球（带柔和珊瑚外溢辉光与收音呼吸光环）。
 */
@Composable
fun SogasoCircularDock(
    selectedTabIndex: Int,
    onSelectTab: (Int) -> Unit,
    onCenterOrbClick: () -> Unit,
    isRecordingSpeech: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    val haptic = LocalHapticFeedback.current

    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(66.dp)
                .drawBehind {
                    // 中央珊瑚球向底部微弱投射的环境光
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(p.accent.copy(alpha = if (p.isDark) 0.28f else 0.14f), Color.Transparent),
                            center = Offset(size.width * 0.5f, size.height * 0.65f),
                            radius = size.height * 1.15f,
                        ),
                        radius = size.height * 1.15f,
                        center = Offset(size.width * 0.5f, size.height * 0.65f),
                    )
                }
                .clip(RoundedCornerShape(999.dp))
                .background(
                    Brush.verticalGradient(
                        listOf(
                            if (p.isDark) Color(0xBF222228) else Color(0xF5FFFFFF),
                            if (p.isDark) Color(0xD9151519) else Color(0xF5F2F4F8),
                        ),
                    ),
                )
                .border(
                    1.dp,
                    Brush.linearGradient(listOf(p.rimTop, p.rimBottom, p.rimSoft)),
                    RoundedCornerShape(999.dp),
                )
                .padding(horizontal = 7.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlyvaDockLens(selected = selectedTabIndex == 0, onClick = { onSelectTab(0) }) { color ->
                SogasoHomeIcon(color = color, size = 20.dp)
            }
            GlyvaDockLens(selected = selectedTabIndex == 1, onClick = { onSelectTab(1) }) { color ->
                SogasoReviewBarsIcon(color = color, size = 20.dp)
            }

            // 中央透光珊瑚光学核心球（复刻图 4 中央发光珊瑚圆镜）
            Box(
                modifier = Modifier.size(54.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (isRecordingSpeech) {
                    OrbBreathingHalo(accentColor = p.accent)
                }
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .drawBehind {
                            drawCircle(
                                brush = Brush.radialGradient(
                                    colors = listOf(p.accent.copy(alpha = 0.58f), Color.Transparent),
                                    center = center,
                                    radius = size.minDimension * 0.85f,
                                ),
                                radius = size.minDimension * 0.85f,
                                center = center,
                            )
                        }
                        .clip(CircleShape)
                        .background(
                            Brush.radialGradient(
                                colors = listOf(p.orbHighlight, p.orbMid, p.orbDeep),
                                center = Offset(26f, 22f),
                                radius = 92f,
                            ),
                        )
                        .border(
                            1.dp,
                            Brush.linearGradient(
                                listOf(Color.White.copy(alpha = 0.72f), p.accent.copy(alpha = 0.35f), Color.White.copy(alpha = 0.30f)),
                            ),
                            CircleShape,
                        )
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onCenterOrbClick()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    SogasoSparkleIcon(color = Color.White, size = 22.dp)
                }
            }

            GlyvaDockLens(selected = selectedTabIndex == 2, onClick = { onSelectTab(2) }) { color ->
                SogasoSearchIcon(color = color, size = 20.dp)
            }
            GlyvaDockLens(selected = selectedTabIndex == 3, onClick = { onSelectTab(3) }) { color ->
                SogasoProfileIcon(color = color, size = 20.dp)
            }
        }
    }
}

@Composable
private fun OrbBreathingHalo(accentColor: Color) {
    val infinite = rememberInfiniteTransition(label = "orbPulse")
    val haloScale by infinite.animateFloat(
        initialValue = 1.0f,
        targetValue = 1.24f,
        animationSpec = infiniteRepeatable(tween(2000, easing = FastOutSlowInEasing), RepeatMode.Restart),
        label = "haloScale",
    )
    val haloAlpha by infinite.animateFloat(
        initialValue = 0.55f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(2000, easing = FastOutSlowInEasing), RepeatMode.Restart),
        label = "haloAlpha",
    )
    Box(
        modifier = Modifier
            .size(52.dp)
            .scale(haloScale)
            .border(1.5.dp, accentColor.copy(alpha = haloAlpha), CircleShape),
    )
}

@Composable
private fun GlyvaDockLens(
    selected: Boolean,
    onClick: () -> Unit,
    icon: @Composable (Color) -> Unit,
) {
    val p = LocalSogasoPalette.current
    val iconColor = when {
        selected && p.isDark -> Color.White
        selected -> p.accent
        else -> p.textSecondary.copy(alpha = 0.85f)
    }

    Box(
        modifier = Modifier
            .size(52.dp)
            .clip(CircleShape)
            .background(
                if (selected) {
                    if (p.isDark) {
                        Brush.radialGradient(
                            colors = listOf(Color(0x52FFFFFF), Color(0x18FFFFFF), Color(0x5018181C)),
                            center = Offset(72f, 118f),
                            radius = 120f,
                        )
                    } else {
                        Brush.radialGradient(listOf(p.accentSoft, Color.White))
                    }
                } else {
                    Brush.verticalGradient(
                        listOf(
                            if (p.isDark) Color(0x28FFFFFF) else Color(0x14000000),
                            if (p.isDark) Color(0x0DFFFFFF) else Color(0x05000000),
                        ),
                    )
                },
            )
            .border(
                width = if (selected) 1.2.dp else 0.9.dp,
                brush = Brush.linearGradient(
                    listOf(
                        if (selected) Color.White.copy(alpha = if (p.isDark) 0.65f else 0.9f) else p.rimTop.copy(alpha = 0.45f),
                        if (selected) p.rimSoft else p.rimBottom.copy(alpha = 0.25f),
                    ),
                ),
                shape = CircleShape,
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        icon(iconColor)
    }
}

/**
 * 光学烟熏玻璃精听播放器条（进度拖动、-10s、倍速、标点、关闭）。
 */
@Composable
fun MiniLyricsPlayerBar(
    titleLine: String,
    subtitle: String,
    isPlaying: Boolean,
    progress: Float,
    positionMs: Long = 0L,
    durationMs: Long = 0L,
    speed: Float = 1.0f,
    onTogglePlay: () -> Unit,
    onSeekFraction: (Float) -> Unit = {},
    onSeekBack10s: () -> Unit = {},
    onQuickMark: () -> Unit,
    onOpenDetail: () -> Unit,
    onClose: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(
                Brush.verticalGradient(
                    listOf(
                        if (p.isDark) Color(0xDE222228) else Color(0xF5FFFFFF),
                        if (p.isDark) Color(0xEA141418) else Color(0xF5F4F5F8),
                    ),
                ),
            )
            .border(1.dp, Brush.linearGradient(listOf(p.rimTop, p.rimBottom)), RoundedCornerShape(22.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(Brush.radialGradient(listOf(p.orbHighlight, p.orbMid, p.orbDeep)))
                    .clickable(onClick = onTogglePlay),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (isPlaying) "❚❚" else "▶",
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = titleLine,
                    style = MaterialTheme.typography.labelMedium,
                    color = p.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (durationMs > 0L) {
                        "${formatMmSs(positionMs)} / ${formatMmSs(durationMs)} · $subtitle"
                    } else {
                        subtitle
                    },
                    fontSize = 10.5.sp,
                    color = p.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            CompactChip("-10s", onClick = onSeekBack10s)
            CompactChip("${speed}×", onClick = onOpenDetail)
            CompactChip("标点", accent = true, onClick = onQuickMark)
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(p.glassElevated)
                    .clickable(onClick = onClose),
                contentAlignment = Alignment.Center,
            ) {
                Text("✕", fontSize = 11.sp, color = p.textSecondary)
            }
        }
        if (durationMs > 0L) {
            Slider(
                value = progress.coerceIn(0f, 1f),
                onValueChange = onSeekFraction,
                modifier = Modifier.fillMaxWidth().height(20.dp),
                colors = SliderDefaults.colors(
                    thumbColor = p.accent,
                    activeTrackColor = p.accent,
                    inactiveTrackColor = p.rimSoft,
                ),
            )
        }
    }
}

@Composable
private fun CompactChip(
    label: String,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    val p = LocalSogasoPalette.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (accent) p.accentSoft else p.glassElevated)
            .border(1.dp, if (accent) p.accent.copy(alpha = 0.5f) else p.rimSoft, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(
            text = label,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            color = if (accent) p.accentSecondary else p.textPrimary,
        )
    }
}

private fun formatMmSs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val m = totalSec / 60L
    val s = totalSec % 60L
    return "%02d:%02d".format(m, s)
}
