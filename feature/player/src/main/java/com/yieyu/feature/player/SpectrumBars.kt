package com.yieyu.feature.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 频谱柱子：数据来自 C/C++（JNI），这里只负责画 */
@Composable
fun SpectrumBars(
    bins: FloatArray,
    modifier: Modifier = Modifier,
    barCount: Int = 32,
    barHeight: Dp = 64.dp,
) {
    val activeColor = MaterialTheme.colorScheme.primary
    val secondaryColor = MaterialTheme.colorScheme.secondary
    // 闲置柱也要看得见：0.14 在深色底上几乎消失，提到 0.30
    val idleColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.30f)

    Canvas(modifier = modifier.fillMaxWidth().height(barHeight)) {
        if (bins.isEmpty()) return@Canvas

        val gap = 3.dp.toPx()
        val barWidth = ((size.width - gap * (barCount - 1)) / barCount).coerceAtLeast(1f)
        val minBar = 2.dp.toPx()
        val radius = CornerRadius(barWidth / 2f, barWidth / 2f)

        for (i in 0 until barCount) {
            val index = i * bins.size / barCount
            val value = bins.getOrElse(index) { 0f }.coerceIn(0f, 1f)
            val height = (value * size.height).coerceAtLeast(minBar)
            drawRoundRect(
                color = when {
                    value > 0.45f -> activeColor
                    value > 0.08f -> secondaryColor
                    else -> idleColor
                },
                topLeft = Offset(i * (barWidth + gap), size.height - height),
                size = Size(barWidth, height),
                cornerRadius = radius,
            )
        }
    }
}
