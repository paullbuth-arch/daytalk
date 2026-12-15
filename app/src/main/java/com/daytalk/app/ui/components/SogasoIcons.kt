package com.daytalk.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 极简零体积自绘矢量图标（替代 25MB 的 material-icons-extended，120 FPS 原生 Canvas 渲染）。
 */
@Composable
fun SogasoHomeIcon(color: Color, size: Dp = 20.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(width = w * 0.085f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path().apply {
            moveTo(w * 0.14f, h * 0.45f)
            lineTo(w * 0.50f, h * 0.14f)
            lineTo(w * 0.86f, h * 0.45f)
            lineTo(w * 0.86f, h * 0.84f)
            lineTo(w * 0.62f, h * 0.84f)
            lineTo(w * 0.62f, h * 0.60f)
            lineTo(w * 0.38f, h * 0.60f)
            lineTo(w * 0.38f, h * 0.84f)
            lineTo(w * 0.14f, h * 0.84f)
            close()
        }
        drawPath(path, color = color, style = stroke)
    }
}

@Composable
fun SogasoReviewBarsIcon(color: Color, size: Dp = 20.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = w * 0.09f
        val xs = floatArrayOf(0.20f, 0.40f, 0.62f, 0.82f)
        val tops = floatArrayOf(0.52f, 0.24f, 0.38f, 0.56f)
        for (i in xs.indices) {
            drawLine(
                color = color,
                start = Offset(w * xs[i], h * 0.80f),
                end = Offset(w * xs[i], h * tops[i]),
                strokeWidth = sw,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
fun SogasoSearchIcon(color: Color, size: Dp = 20.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val sw = w * 0.085f
        drawCircle(
            color = color,
            radius = w * 0.28f,
            center = Offset(w * 0.44f, w * 0.44f),
            style = Stroke(width = sw),
        )
        drawLine(
            color = color,
            start = Offset(w * 0.65f, w * 0.65f),
            end = Offset(w * 0.85f, w * 0.85f),
            strokeWidth = sw,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
fun SogasoProfileIcon(color: Color, size: Dp = 20.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = w * 0.085f
        drawCircle(
            color = color,
            radius = w * 0.16f,
            center = Offset(w * 0.50f, h * 0.32f),
            style = Stroke(width = sw),
        )
        val arcPath = Path().apply {
            moveTo(w * 0.20f, h * 0.82f)
            cubicTo(w * 0.20f, h * 0.58f, w * 0.80f, h * 0.58f, w * 0.80f, h * 0.82f)
        }
        drawPath(arcPath, color = color, style = Stroke(width = sw, cap = StrokeCap.Round))
    }
}

@Composable
fun SogasoSparkleIcon(color: Color, size: Dp = 22.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val cx = w * 0.5f
        val cy = h * 0.5f
        val inner = w * 0.12f
        val path = Path().apply {
            moveTo(cx, h * 0.08f)
            quadraticTo(cx + inner, cy - inner, w * 0.92f, cy)
            quadraticTo(cx + inner, cy + inner, cx, h * 0.92f)
            quadraticTo(cx - inner, cy + inner, w * 0.08f, cy)
            quadraticTo(cx - inner, cy - inner, cx, h * 0.08f)
            close()
        }
        drawPath(path, color = color)
    }
}

/**
 * Glyva 风格声学微距光学四点阵列图标（顶部左上角玻璃圆镜按钮用）。
 */
@Composable
fun GlyvaOpticalDotsIcon(color: Color, size: Dp = 18.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val cx = w * 0.5f
        val cy = h * 0.5f
        val rBig = w * 0.125f
        val rSmall = w * 0.068f
        val offset = w * 0.27f
        val diag = w * 0.21f
        // 四向主光点
        drawCircle(color = color, radius = rBig, center = Offset(cx, cy - offset))
        drawCircle(color = color, radius = rBig, center = Offset(cx, cy + offset))
        drawCircle(color = color, radius = rBig, center = Offset(cx - offset, cy))
        drawCircle(color = color, radius = rBig, center = Offset(cx + offset, cy))
        // 斜向微点
        val sub = color.copy(alpha = 0.55f)
        drawCircle(color = sub, radius = rSmall, center = Offset(cx - diag, cy - diag))
        drawCircle(color = sub, radius = rSmall, center = Offset(cx + diag, cy - diag))
        drawCircle(color = sub, radius = rSmall, center = Offset(cx - diag, cy + diag))
        drawCircle(color = sub, radius = rSmall, center = Offset(cx + diag, cy + diag))
    }
}

/**
 * 极细现代通知铃铛图标（顶部右上角玻璃圆镜按钮用）。
 */
@Composable
fun GlyvaBellIcon(color: Color, size: Dp = 18.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = w * 0.085f
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val bell = Path().apply {
            moveTo(w * 0.26f, h * 0.66f)
            lineTo(w * 0.26f, h * 0.44f)
            cubicTo(w * 0.26f, h * 0.22f, w * 0.74f, h * 0.22f, w * 0.74f, h * 0.44f)
            lineTo(w * 0.74f, h * 0.66f)
            lineTo(w * 0.84f, h * 0.75f)
            lineTo(w * 0.16f, h * 0.75f)
            close()
        }
        drawPath(bell, color = color, style = stroke)
        drawLine(
            color = color,
            start = Offset(w * 0.42f, h * 0.86f),
            end = Offset(w * 0.58f, h * 0.86f),
            strokeWidth = sw,
            cap = StrokeCap.Round,
        )
    }
}

/**
 * 极简麦克风图标（底栏中心主录音开关用）。
 */
@Composable
fun EditorialMicIcon(color: Color, size: Dp = 20.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = w * 0.095f
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.35f, h * 0.14f),
            size = androidx.compose.ui.geometry.Size(w * 0.30f, h * 0.44f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.15f, w * 0.15f),
            style = stroke,
        )
        val arcPath = Path().apply {
            moveTo(w * 0.22f, h * 0.48f)
            cubicTo(w * 0.22f, h * 0.74f, w * 0.78f, h * 0.74f, w * 0.78f, h * 0.48f)
        }
        drawPath(arcPath, color = color, style = stroke)
        drawLine(
            color = color,
            start = Offset(w * 0.50f, h * 0.68f),
            end = Offset(w * 0.50f, h * 0.86f),
            strokeWidth = sw,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(w * 0.34f, h * 0.86f),
            end = Offset(w * 0.66f, h * 0.86f),
            strokeWidth = sw,
            cap = StrokeCap.Round,
        )
    }
}

/**
 * 极简双竖暂停图标（底栏中心监听/录音中暂停态用）。
 */
@Composable
fun EditorialPauseIcon(color: Color, size: Dp = 20.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val barW = w * 0.17f
        val barH = h * 0.54f
        val topY = (h - barH) * 0.5f
        val r = barW * 0.45f
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.26f, topY),
            size = androidx.compose.ui.geometry.Size(barW, barH),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
        )
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.57f, topY),
            size = androidx.compose.ui.geometry.Size(barW, barH),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
        )
    }
}

/**
 * 极简设置滑块图标（底栏「设置」Tab 用，替代人像轮廓更直觉）。
 */
@Composable
fun EditorialSlidersIcon(color: Color, size: Dp = 20.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = w * 0.085f
        val rows = floatArrayOf(0.28f, 0.50f, 0.72f)
        val knobs = floatArrayOf(0.36f, 0.68f, 0.44f)
        for (i in rows.indices) {
            val y = h * rows[i]
            drawLine(
                color = color,
                start = Offset(w * 0.16f, y),
                end = Offset(w * 0.84f, y),
                strokeWidth = sw,
                cap = StrokeCap.Round,
            )
            drawCircle(
                color = color,
                radius = w * 0.095f,
                center = Offset(w * knobs[i], y),
            )
        }
    }
}
