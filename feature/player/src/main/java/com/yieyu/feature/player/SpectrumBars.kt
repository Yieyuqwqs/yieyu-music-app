package com.yieyu.feature.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.SpectrumStyle
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 播放页频谱：数据来自 C/C++ FFT（JNI，32 bins，约 20fps），这里只负责画。
 * 四种样式共用同一份 bins，不新增采样/动画循环——帧预算与旧柱状一致：
 * 单 Canvas、绘制元素封顶（环形 48 辐条 / 粒子 72 颗），暂停时 bins 衰减到 0
 * 画面自然静止，不空转重绘。
 *
 * 节拍同步：[beatPulse] 是 C++ onset 检测的衰减脉冲（0..1，与 bins 同
 * 20fps 节拍到达），四种样式统一乘一个有界增益因子（柱高/辐条/波幅/
 * 粒子升力），鼓点落下整幅画面一起呼吸。开关关时上层传 0，画面与
 * 旧行为逐像素一致；脉冲不新增重绘——bins 不变时它也不变。
 */
@Composable
fun SpectrumView(
    bins: FloatArray,
    style: SpectrumStyle,
    modifier: Modifier = Modifier,
    barHeight: Dp = 48.dp,
    beatPulse: Float = 0f,
) {
    // 脉冲增益封顶 +28%：呼吸感够了，再大就抢歌词/封面的戏
    val pulseGain = 1f + beatPulse.coerceIn(0f, 1f) * 0.28f
    when (style) {
        SpectrumStyle.BARS ->
            SpectrumBars(bins, modifier, barHeight = barHeight, pulseGain = pulseGain)
        SpectrumStyle.RING -> SpectrumRing(bins, modifier, barHeight, pulseGain)
        SpectrumStyle.WAVE -> SpectrumWave(bins, modifier, barHeight, pulseGain)
        SpectrumStyle.PARTICLES ->
            SpectrumParticles(bins, modifier, barHeight, pulseGain)
    }
}

/** 频谱柱子（原样式，保留兼容） */
@Composable
fun SpectrumBars(
    bins: FloatArray,
    modifier: Modifier = Modifier,
    barCount: Int = 32,
    barHeight: Dp = 64.dp,
    pulseGain: Float = 1f,
) {
    val colors = spectrumColors()

    Canvas(modifier = modifier.fillMaxWidth().height(barHeight)) {
        if (bins.isEmpty()) return@Canvas

        val gap = 3.dp.toPx()
        val barWidth = ((size.width - gap * (barCount - 1)) / barCount).coerceAtLeast(1f)
        val minBar = 2.dp.toPx()
        val radius = CornerRadius(barWidth / 2f, barWidth / 2f)

        for (i in 0 until barCount) {
            val value = bins.sampleAt(i, barCount)
            val height = (value * pulseGain * size.height)
                .coerceIn(minBar, size.height)
            drawRoundRect(
                color = colors.forValue(value),
                topLeft = Offset(i * (barWidth + gap), size.height - height),
                size = Size(barWidth, height),
                cornerRadius = radius,
            )
        }
    }
}

/** 环形：辐条绕中心一圈，低频在正上方顺时针排开；内圈留空给呼吸感 */
@Composable
private fun SpectrumRing(
    bins: FloatArray,
    modifier: Modifier,
    height: Dp,
    pulseGain: Float = 1f,
) {
    val colors = spectrumColors()
    // 48 个方向向量定死：预计算，不每帧（20fps）重算 cos/sin
    val dirs = remember {
        Array(48) { i ->
            val angle = -PI.toFloat() / 2f + i * 2f * PI.toFloat() / 48
            Offset(cos(angle), sin(angle))
        }
    }
    Canvas(modifier = modifier.fillMaxWidth().height(height)) {
        if (bins.isEmpty()) return@Canvas
        val spokes = 48
        val center = Offset(size.width / 2f, size.height / 2f)
        val outer = size.minDimension / 2f
        val inner = outer * 0.42f
        val maxLen = outer - inner
        val stroke = (2f * PI.toFloat() * outer / spokes * 0.55f).coerceAtLeast(1.5f)
        for (i in 0 until spokes) {
            // 镜像排布：左右对称，低频在顶部、高频在底部汇合，不显断口
            val mirrored = if (i <= spokes / 2) i else spokes - i
            val v = bins.sampleAt(mirrored, spokes / 2 + 1)
            val len = (v * pulseGain * maxLen).coerceIn(2.dp.toPx(), maxLen)
            val dir = dirs[i]
            drawLine(
                color = colors.forValue(v),
                start = center + dir * inner,
                end = center + dir * (inner + len),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
        // 中心呼吸点：整体能量驱动半径，静音时只剩小点
        val energy = bins.average().toFloat().coerceIn(0f, 1f)
        drawCircle(
            color = colors.active.copy(
                alpha = (0.25f + energy * 0.55f) * pulseGain.coerceAtMost(1.15f),
            ),
            radius = inner * (0.22f + energy * 0.5f) * pulseGain,
            center = center,
        )
    }
}

/** 波形：bins 平滑成连续曲线 + 下方镜像填充，像一条声波带 */
@Composable
private fun SpectrumWave(
    bins: FloatArray,
    modifier: Modifier,
    height: Dp,
    pulseGain: Float = 1f,
) {
    val colors = spectrumColors()
    // 三条 Path 复用并 reset：不每帧分配（20fps × 3）
    val top = remember { Path() }
    val fill = remember { Path() }
    val bottom = remember { Path() }
    Canvas(modifier = modifier.fillMaxWidth().height(height)) {
        if (bins.isEmpty()) return@Canvas
        val points = 48
        val midY = size.height / 2f
        val amp = size.height / 2f * 0.92f * pulseGain
        val stepX = size.width / (points - 1)
        top.reset()
        fill.reset()
        var prevY = midY
        for (i in 0 until points) {
            val v = bins.sampleAt(i, points)
            // 两端收口到中线，波形带不硬切在边缘
            val edge = sin(PI.toFloat() * i / (points - 1)).coerceIn(0f, 1f)
            val y = midY - v * amp * (0.25f + 0.75f * edge)
            val x = i * stepX
            if (i == 0) {
                top.moveTo(x, y)
                fill.moveTo(x, midY)
                fill.lineTo(x, y)
            } else {
                val prevX = (i - 1) * stepX
                top.quadraticTo(prevX + stepX / 2f, (prevY + y) / 2f, x, y)
                fill.lineTo(x, y)
            }
            prevY = y
        }
        fill.lineTo(size.width, midY)
        fill.close()
        drawPath(fill, color = colors.active.copy(alpha = 0.18f))
        drawPath(
            top,
            color = colors.active,
            style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round),
        )
        // 镜像下半：同曲线翻到中线下，透明度减半
        bottom.reset()
        for (i in 0 until points) {
            val v = bins.sampleAt(i, points)
            val edge = sin(PI.toFloat() * i / (points - 1)).coerceIn(0f, 1f)
            val y = midY + v * amp * (0.25f + 0.75f * edge)
            if (i == 0) bottom.moveTo(0f, y) else bottom.lineTo(i * stepX, y)
        }
        drawPath(
            bottom,
            color = colors.secondary.copy(alpha = 0.45f),
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}

/**
 * 粒子：固定 72 颗确定性粒子（位置由序号伪随机定死，不逐帧乱跳），
 * 每颗绑一个频段，高度/大小/透明度随该段能量浮动。
 * 不跑独立动画时钟——bins 20fps 更新就是它的帧率，暂停即静止。
 */
@Composable
private fun SpectrumParticles(
    bins: FloatArray,
    modifier: Modifier,
    height: Dp,
    pulseGain: Float = 1f,
) {
    val colors = spectrumColors()
    // 确定性种子序列定死：预计算三组分数，不每帧重跑伪随机
    val seeds = remember {
        var rnd = 987_654_321
        fun nextFrac(): Float {
            rnd = rnd * 1_103_515_245 + 12_345
            return abs(rnd % 1000) / 1000f
        }
        FloatArray(72 * 3) { nextFrac() }
    }
    Canvas(modifier = modifier.fillMaxWidth().height(height)) {
        if (bins.isEmpty()) return@Canvas
        val count = 72
        for (i in 0 until count) {
            val xFrac = seeds[i * 3]
            val band = (seeds[i * 3 + 1] * bins.size).toInt()
                .coerceIn(0, bins.size - 1)
            val jitter = seeds[i * 3 + 2]
            val value = bins[band].coerceIn(0f, 1f)
            // 静置时贴底微光，能量越大升得越高；jitter 让同频段粒子错开高度
            val lift = (value * pulseGain * (0.55f + jitter * 0.45f))
                .coerceAtMost(1f)
            val x = xFrac * size.width +
                sin((i * 1.7f) + value * 6f) * 3.dp.toPx() * value
            val y = size.height - (0.06f + lift * 0.88f) * size.height
            val radius = (1.2f + value * pulseGain * 3.2f + jitter * 1.2f)
                .dp.toPx() / 2f
            drawCircle(
                color = colors.forValue(value)
                    .copy(alpha = 0.25f + value * 0.75f),
                radius = radius,
                center = Offset(x, y),
            )
        }
    }
}

private class SpectrumColors(
    val active: Color,
    val secondary: Color,
    val idle: Color,
) {
    fun forValue(value: Float): Color = when {
        value > 0.45f -> active
        value > 0.08f -> secondary
        else -> idle
    }
}

@Composable
private fun spectrumColors(): SpectrumColors = SpectrumColors(
    active = MaterialTheme.colorScheme.primary,
    secondary = MaterialTheme.colorScheme.secondary,
    // 闲置也要看得见：0.14 在深色底上几乎消失，提到 0.30
    idle = MaterialTheme.colorScheme.primary.copy(alpha = 0.30f),
)

/** 把 bins 线性重采样到 [count] 个点（32 bins → 48 点时平滑插值，不跳格） */
private fun FloatArray.sampleAt(index: Int, count: Int): Float {
    if (isEmpty() || count <= 1) return firstOrNull()?.coerceIn(0f, 1f) ?: 0f
    val pos = index.toFloat() / (count - 1) * (size - 1)
    val lo = pos.toInt().coerceIn(0, size - 1)
    val hi = (lo + 1).coerceAtMost(size - 1)
    val frac = pos - lo
    return (this[lo] * (1f - frac) + this[hi] * frac).coerceIn(0f, 1f)
}
