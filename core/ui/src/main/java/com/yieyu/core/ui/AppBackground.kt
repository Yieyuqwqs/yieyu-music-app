package com.yieyu.core.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/**
 * 水墨雪景背景（纯绘制，不占体积）：
 * 天空渐变 -> 三层远山 -> 飘雪 -> 水面柔光。
 */
@Composable
fun AppBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit = {},
) {
    Box(modifier = modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            drawRect(
                brush = Brush.verticalGradient(
                    0f to Color(0xFFF7FAFD),
                    0.35f to Color(0xFFE4EDF6),
                    0.7f to Color(0xFFCFDDEB),
                    1f to Color(0xFFB9CBDD),
                ),
            )

            // 三层远山，越远越淡
            mountainLayer(w, h, baseRatio = 0.46f, heightRatio = 0.13f, color = Color(0x2E5C7FA8), seed = 7)
            mountainLayer(w, h, baseRatio = 0.58f, heightRatio = 0.18f, color = Color(0x3D40628C), seed = 21)
            mountainLayer(w, h, baseRatio = 0.72f, heightRatio = 0.22f, color = Color(0x52405E86), seed = 43)

            // 飘雪：确定性伪随机，避免每帧乱跳
            var rnd = 12_345
            repeat(140) {
                rnd = rnd * 1_103_515_245 + 12_345
                val x = abs(rnd % 1000) / 1000f * w
                rnd = rnd * 1_103_515_245 + 12_345
                val y = abs(rnd % 1000) / 1000f * h * 0.9f
                rnd = rnd * 1_103_515_245 + 12_345
                val r = (abs(rnd % 100) / 100f) * 2.4.dp.toPx() + 0.6.dp.toPx()
                drawCircle(color = Color.White.copy(alpha = 0.75f), radius = r, center = Offset(x, y))
            }

            // 底部柔光，给迷你播放条压暗一点层次
            drawRect(
                brush = Brush.verticalGradient(
                    h * 0.72f to Color.Transparent,
                    h to Color(0x1A20303F),
                ),
            )
        }
        content()
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.mountainLayer(
    w: Float,
    h: Float,
    baseRatio: Float,
    heightRatio: Float,
    color: Color,
    seed: Int,
) {
    val baseY = h * baseRatio
    val amp = h * heightRatio
    val path = Path().apply {
        moveTo(0f, baseY)
        var x = 0f
        var i = 0
        var rnd = seed
        while (x < w) {
            val step = w / 5.5f
            rnd = rnd * 1_103_515_245 + 12_345
            val peak = baseY - amp * (0.35f + abs(rnd % 100) / 160f)
            quadraticTo(x + step / 2f, peak, x + step, baseY - amp * 0.12f)
            x += step
            i++
        }
        lineTo(w, h)
        lineTo(0f, h)
        close()
    }
    drawPath(path = path, color = color)
}
