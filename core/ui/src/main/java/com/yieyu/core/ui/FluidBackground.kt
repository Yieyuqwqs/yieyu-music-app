package com.yieyu.core.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver

/**
 * 按封面主色渲染的流体背景：两团缓慢流动的光斑 + 深色底。
 * 参考 Apple Music 播放页的取色流体思路（自行实现，无第三方渲染库）。
 */
@Composable
fun FluidBackground(
    coverColor: Color,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val animated by animateColorAsState(targetValue = coverColor, animationSpec = tween(900), label = "fluid")
    val transition = rememberInfiniteTransition(label = "fluid-flow")
    val drift by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(14_000), RepeatMode.Reverse),
        label = "drift",
    )

    Box(modifier = modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            drawRect(
                brush = Brush.verticalGradient(
                    listOf(
                        animated.copy(alpha = 0.55f).compositeOver(Color(0xFF10131A)),
                        Color(0xFF0B0E14),
                        animated.copy(alpha = 0.35f).compositeOver(Color(0xFF0B0E14)),
                    ),
                ),
            )

            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(animated.copy(alpha = 0.55f), Color.Transparent),
                    center = Offset(w * (0.25f + drift * 0.2f), h * 0.28f),
                    radius = w * 0.85f,
                ),
                radius = w * 0.85f,
                center = Offset(w * (0.25f + drift * 0.2f), h * 0.28f),
            )

            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF7C4DFF).copy(alpha = 0.35f), Color.Transparent),
                    center = Offset(w * (0.8f - drift * 0.25f), h * 0.72f),
                    radius = w * 0.7f,
                ),
                radius = w * 0.7f,
                center = Offset(w * (0.8f - drift * 0.25f), h * 0.72f),
            )
        }
        content()
    }
}

