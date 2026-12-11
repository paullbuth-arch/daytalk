package com.daytalk.app.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.daytalk.app.ui.theme.LocalSogasoPalette

/**
 * 5×7 精密 LED 点阵字形表（纯代码零字体包，对齐 Glyva / OMO X 点阵美学）。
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
 * 原生 120 FPS Compose Canvas 精密点阵数字组件。
 */
@Composable
fun DotMatrixText(
    text: String,
    dotSize: Dp = 4.dp,
    color: Color = LocalSogasoPalette.current.textPrimary,
    modifier: Modifier = Modifier,
) {
    val gapFactor = 1.45f
    val charGapFactor = 2.15f
    val totalCols = remember(text) {
        if (text.isEmpty()) 1f else text.length * 5f + (text.length - 1) * (charGapFactor / gapFactor)
    }
    val widthDp = dotSize * (totalCols * gapFactor)
    val heightDp = dotSize * (7f * gapFactor)

    Canvas(modifier = modifier.width(widthDp).height(heightDp)) {
        val dPx = dotSize.toPx()
        val gap = dPx * gapFactor
        val charGap = dPx * charGapFactor
        val radius = dPx * 0.56f
        var xOffset = 0f

        for (ch in text) {
            val glyph = DotMatrixGlyphs.map[ch]
            if (glyph == null) {
                xOffset += gap * 2f
                continue
            }
            for (row in 0 until 7) {
                val rowBits = glyph[row]
                for (col in 0 until 5) {
                    if (rowBits[col] == '1') {
                        drawCircle(
                            color = color,
                            radius = radius,
                            center = Offset(xOffset + col * gap + radius, row * gap + radius),
                        )
                    }
                }
            }
            xOffset += 5f * gap + charGap
        }
    }
}

/**
 * Sogaso 三层体积光弥散氛围背景（纯径向渐变 Canvas，零位图消耗）。
 */
@Composable
fun SogasoAtmosphericBackground(modifier: Modifier = Modifier) {
    val p = LocalSogasoPalette.current
    Canvas(modifier = modifier.fillMaxSize().background(p.canvas)) {
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(p.ambientTop, Color.Transparent),
                center = Offset(size.width * 0.52f, -size.height * 0.04f),
                radius = size.width * 0.85f,
            ),
            radius = size.width * 0.85f,
            center = Offset(size.width * 0.52f, -size.height * 0.04f),
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(p.ambientRight, Color.Transparent),
                center = Offset(size.width * 1.05f, size.height * 0.34f),
                radius = size.width * 0.65f,
            ),
            radius = size.width * 0.65f,
            center = Offset(size.width * 1.05f, size.height * 0.34f),
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(p.ambientBottom, Color.Transparent),
                center = Offset(size.width * 0.05f, size.height * 0.92f),
                radius = size.width * 0.72f,
            ),
            radius = size.width * 0.72f,
            center = Offset(size.width * 0.05f, size.height * 0.92f),
        )
    }
}

/**
 * 液态烟熏玻璃 Bento 卡片：支持方向高光描边与 HeadThing 瓷白撞色暗黑模式。
 */
@Composable
fun LiquidGlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 26.dp,
    obsidianContrast: Boolean = false,
    highlightedBorder: Boolean = false,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val p = LocalSogasoPalette.current
    val shape = RoundedCornerShape(cornerRadius)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(targetValue = if (pressed && onClick != null) 0.98f else 1f, label = "cardScale")

    val bgBrush = if (obsidianContrast) {
        Brush.linearGradient(listOf(p.obsidianTop, p.obsidianBottom))
    } else {
        Brush.linearGradient(listOf(p.glassTop, p.glassMid, p.glassBottom))
    }

    val rimBrush = when {
        highlightedBorder -> Brush.linearGradient(listOf(p.accent.copy(alpha = 0.75f), p.accentSecondary.copy(alpha = 0.35f)))
        obsidianContrast -> Brush.linearGradient(listOf(Color.White.copy(alpha = 0.22f), Color.White.copy(alpha = 0.05f)))
        else -> Brush.linearGradient(listOf(p.rimTop, p.rimBottom))
    }

    Box(
        modifier = modifier
            .scale(scale)
            .clip(shape)
            .background(bgBrush)
            .border(1.dp, rimBrush, shape)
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
 * Glyva + AION 发光平滑声场曲线 + 垂直虚线游标 + 发光光环节点（支持点按定位任意时段）。
 */
@Composable
fun LuminousAcousticCurve(
    values: List<Float>,
    selectedIndex: Int,
    onSelectIndex: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    val safeValues = if (values.size >= 2) values else listOf(0.2f, 0.35f, 0.6f, 0.3f, 0.5f, 0.4f, 0.25f)
    val sel = selectedIndex.coerceIn(0, safeValues.lastIndex)

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(112.dp)
            .pointerInput(safeValues.size) {
                detectTapGestures { offset ->
                    val frac = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    val idx = (frac * (safeValues.size - 1) + 0.5f).toInt().coerceIn(0, safeValues.lastIndex)
                    onSelectIndex(idx)
                }
            },
    ) {
        val padX = 14.dp.toPx()
        val topY = 16.dp.toPx()
        val botY = size.height - 16.dp.toPx()
        val maxRaw = safeValues.maxOrNull() ?: 0f
        val isQuietDay = maxRaw <= 0.001f
        val quietWave = listOf(0.16f, 0.24f, 0.19f, 0.28f, 0.21f, 0.25f, 0.17f)
        val maxVal = maxRaw.coerceAtLeast(1f)

        val pts = safeValues.mapIndexed { i, v ->
            val x = padX + (i.toFloat() / (safeValues.size - 1)) * (size.width - padX * 2f)
            val norm = if (isQuietDay) {
                quietWave[i % quietWave.size]
            } else {
                (v / maxVal).coerceIn(0.08f, 1f)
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
            lineTo(pts.last().x, size.height)
            lineTo(pts.first().x, size.height)
            close()
        }

        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(p.accent.copy(alpha = 0.34f), Color.Transparent),
                startY = topY,
                endY = size.height,
            ),
        )

        drawPath(
            path = curvePath,
            brush = Brush.horizontalGradient(
                colors = listOf(p.textSecondary.copy(alpha = 0.45f), p.accent, p.accentSecondary),
            ),
            style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round),
        )

        val focus = pts[sel]
        drawLine(
            color = p.textSecondary.copy(alpha = 0.48f),
            start = focus,
            end = Offset(focus.x, size.height),
            strokeWidth = 1.2.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 9f), 0f),
        )
        drawCircle(
            color = p.accent.copy(alpha = 0.24f),
            radius = 11.dp.toPx(),
            center = focus,
        )
        drawCircle(
            color = p.textPrimary.copy(alpha = 0.48f),
            radius = 11.dp.toPx(),
            center = focus,
            style = Stroke(width = 1.dp.toPx()),
        )
        drawCircle(
            color = p.textPrimary,
            radius = 3.6.dp.toPx(),
            center = focus,
        )
    }
}

/**
 * Glyva 式点阵弧形进度仪。
 */
@Composable
fun DottedRadialGauge(
    progress: Float,
    modifier: Modifier = Modifier.size(56.dp),
) {
    val p = LocalSogasoPalette.current
    val clamped = progress.coerceIn(0f, 1f)
    Canvas(modifier = modifier) {
        val totalDots = 19
        val activeDots = (clamped * totalDots).toInt()
        val radius = (size.minDimension / 2f) - 5.dp.toPx()
        val cx = size.width / 2f
        val cy = size.height / 2f
        val startDeg = 140.0
        val sweepDeg = 260.0
        val dotRadius = 2.1.dp.toPx()

        for (i in 0 until totalDots) {
            val frac = i.toDouble() / (totalDots - 1).coerceAtLeast(1)
            val rad = Math.toRadians(startDeg + sweepDeg * frac)
            val x = cx + (radius * kotlin.math.cos(rad)).toFloat()
            val y = cy + (radius * kotlin.math.sin(rad)).toFloat()
            val isActive = i < activeDots
            if (isActive) {
                drawCircle(
                    color = p.accent.copy(alpha = 0.28f),
                    radius = dotRadius * 1.9f,
                    center = Offset(x, y),
                )
            }
            drawCircle(
                color = if (isActive) p.accent else p.rimTop,
                radius = if (isActive) dotRadius * 1.15f else dotRadius * 0.85f,
                center = Offset(x, y),
            )
        }
    }
}

/**
 * Glyva 式精密底部微刻度尺（含 1 根发光亮点指针）。
 */
@Composable
fun MicroRulerScale(
    highlightRatio: Float = 0.90f,
    onDarkSurface: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    val tickColor = if (onDarkSurface) Color(0x73F4F5F0) else p.textTertiary
    Canvas(modifier = modifier.fillMaxWidth().height(16.dp)) {
        val count = 24
        val activeIdx = (highlightRatio.coerceIn(0f, 1f) * (count - 1)).toInt()
        val step = size.width / (count - 1).coerceAtLeast(1)
        for (i in 0 until count) {
            val x = i * step
            val isGlow = i == activeIdx
            val h = when {
                isGlow -> size.height
                i % 5 == 0 -> size.height * 0.62f
                else -> size.height * 0.34f
            }
            drawLine(
                color = if (isGlow) p.accent else tickColor,
                start = Offset(x, size.height),
                end = Offset(x, size.height - h),
                strokeWidth = if (isGlow) 2.4.dp.toPx() else 1.2.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
    }
}

/**
 * OMO X 风格三态分段胶囊选择器（省电守候 / 专注会议 / 暂停监听）。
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
            .background(p.glassElevated)
            .border(1.dp, p.rimSoft, RoundedCornerShape(999.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEachIndexed { idx, label ->
            val selected = idx == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(999.dp))
                    .background(if (selected) p.textPrimary else Color.Transparent)
                    .clickable { onSelect(idx) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) p.canvas else p.textSecondary,
                )
            }
        }
    }
}

/**
 * Sogaso Glyva 标志性 5 孔圆形毛玻璃底栏 + 居中 3D 发光呼吸核心球（✦）。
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

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(68.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(p.dockBg)
            .border(1.dp, p.rimTop, RoundedCornerShape(999.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DockCircleItem(label = "今天", selected = selectedTabIndex == 0, onClick = { onSelectTab(0) }) { color ->
            SogasoHomeIcon(color = color, size = 19.dp)
        }
        DockCircleItem(label = "复盘", selected = selectedTabIndex == 1, onClick = { onSelectTab(1) }) { color ->
            SogasoReviewBarsIcon(color = color, size = 19.dp)
        }

        // 中央 3D 发光液态玻璃核心球：仅在真正录人声时呼吸，静止态零 GPU 重绘省电！
        Box(contentAlignment = Alignment.Center) {
            if (isRecordingSpeech) {
                OrbBreathingHalo(accentColor = p.accent)
            } else {
                Box(
                    modifier = Modifier
                        .size(58.dp)
                        .border(1.dp, p.accent.copy(alpha = 0.24f), CircleShape),
                )
            }
            Box(
                modifier = Modifier
                    .size(54.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(p.orbHighlight, p.orbMid, p.orbDeep),
                            center = Offset(18f, 16f),
                            radius = 92f,
                        ),
                    )
                    .border(1.dp, Color.White.copy(alpha = 0.42f), CircleShape)
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onCenterOrbClick()
                    },
                contentAlignment = Alignment.Center,
            ) {
                SogasoSparkleIcon(color = Color.White, size = 22.dp)
            }
        }

        DockCircleItem(label = "回溯", selected = selectedTabIndex == 2, onClick = { onSelectTab(2) }) { color ->
            SogasoSearchIcon(color = color, size = 19.dp)
        }
        DockCircleItem(label = "我的", selected = selectedTabIndex == 3, onClick = { onSelectTab(3) }) { color ->
            SogasoProfileIcon(color = color, size = 19.dp)
        }
    }
}

@Composable
private fun OrbBreathingHalo(accentColor: Color) {
    val infinite = rememberInfiniteTransition(label = "orbPulse")
    val haloScale by infinite.animateFloat(
        initialValue = 0.96f,
        targetValue = 1.22f,
        animationSpec = infiniteRepeatable(tween(2600, easing = FastOutSlowInEasing), RepeatMode.Restart),
        label = "haloScale",
    )
    val haloAlpha by infinite.animateFloat(
        initialValue = 0.48f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(2600, easing = FastOutSlowInEasing), RepeatMode.Restart),
        label = "haloAlpha",
    )
    Box(
        modifier = Modifier
            .size(56.dp)
            .scale(haloScale)
            .border(1.5.dp, accentColor.copy(alpha = haloAlpha), CircleShape),
    )
}

@Composable
private fun DockCircleItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    icon: @Composable (Color) -> Unit,
) {
    val p = LocalSogasoPalette.current
    val fg = if (selected) p.textPrimary else p.textSecondary
    Column(
        modifier = Modifier
            .size(50.dp)
            .clip(CircleShape)
            .background(if (selected) p.glassElevated else Color.Transparent)
            .then(
                if (selected) Modifier.border(1.dp, p.rimTop, CircleShape) else Modifier,
            )
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        icon(fg)
        Text(
            text = label,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            maxLines = 1,
        )
    }
}

/**
 * 悬浮小宇宙式歌词精听迷你条（有播放音频时浮现在圆形底栏上方）。
 */
@Composable
fun MiniLyricsPlayerBar(
    titleLine: String,
    subtitle: String,
    isPlaying: Boolean,
    progress: Float,
    onTogglePlay: () -> Unit,
    onQuickMark: () -> Unit,
    onOpenDetail: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalSogasoPalette.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(p.dockBg)
            .border(1.dp, p.rimTop, RoundedCornerShape(20.dp))
            .clickable(onClick = onOpenDetail),
    ) {
        // 顶部进度细光条
        Box(
            modifier = Modifier
                .fillMaxWidth(progress.coerceIn(0.02f, 1f))
                .height(2.dp)
                .background(Brush.horizontalGradient(listOf(p.accent, p.accentSecondary))),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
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
                    text = subtitle,
                    fontSize = 10.5.sp,
                    color = p.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.accentSoft)
                    .clickable(onClick = onQuickMark)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text("📍", fontSize = 11.sp, color = p.accent)
            }
        }
    }
}
