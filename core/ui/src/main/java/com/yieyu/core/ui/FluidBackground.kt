package com.yieyu.core.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 按封面主色渲染的流体背景：两团缓慢流动的光斑 + 深色底。
 * 参考 Apple Music 播放页的取色流体思路（自行实现，无第三方渲染库）。
 *
 * 帧预算：
 * - [isPlaying]=false 时漂移停在原地（动画协程取消，值保留），不空转重绘；
 * - 漂移值量化成 [DRIFT_STEPS] 档，Canvas 只在档位变化时重绘（约 8fps），
 *   光斑移动极慢，量化步进肉眼不可见；
 * - 三支 Brush 按（颜色/尺寸/档位）remember，不在 draw 里每帧新建。
 *
 * @param isPlaying 是否正在播放（或有播放意图）；默认 true 兼容旧调用方，
 * 播放页应传 playWhenReady，暂停即停漂移。
 */
@Composable
fun FluidBackground(
    coverColor: Color,
    modifier: Modifier = Modifier,
    isPlaying: Boolean = true,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val animated by animateColorAsState(targetValue = coverColor, animationSpec = tween(900), label = "fluid")

    val drift = remember { Animatable(0f) }
    var driftTarget by remember { mutableFloatStateOf(1f) }
    LaunchedEffect(isPlaying) {
        if (!isPlaying) return@LaunchedEffect
        // 往返漂移；暂停时本 effect 被取消，Animatable 停在当前值，
        // 恢复时按剩余距离比例续跑同一方向，不跳变、不反向。
        while (true) {
            val distance = abs(driftTarget - drift.value)
            if (distance < 0.001f) {
                driftTarget = 1f - driftTarget
                continue
            }
            drift.animateTo(
                targetValue = driftTarget,
                animationSpec = tween(
                    durationMillis = (DRIFT_PERIOD_MS * distance).toInt().coerceAtLeast(1),
                    easing = LinearEasing,
                ),
            )
            driftTarget = 1f - driftTarget
        }
    }
    // 量化档位：derivedStateOf 只在档位变化时通知，Canvas 不逐帧重绘
    val driftStep by remember {
        derivedStateOf { (drift.value * DRIFT_STEPS).roundToInt() / DRIFT_STEPS.toFloat() }
    }

    // 用户设了自定义背景图时，流体层只叠光斑、不铺满底色，
    // 让根布局的背景图在播放页也透出来；没设图时保持原来的深色底
    val hasCustomImage = LocalYieYuTokens.current.hasBackgroundImage
    val baseAlpha = if (hasCustomImage) 0.35f else 1f

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val brushes = remember(animated, baseAlpha, canvasSize, driftStep) {
        if (canvasSize == IntSize.Zero) {
            null
        } else {
            val w = canvasSize.width.toFloat()
            val h = canvasSize.height.toFloat()
            FluidBrushes(
                base = Brush.verticalGradient(
                    listOf(
                        animated.copy(alpha = 0.55f)
                            .compositeOver(Color(0xFF10131A)).copy(alpha = baseAlpha),
                        Color(0xFF0B0E14).copy(alpha = baseAlpha),
                        animated.copy(alpha = 0.35f)
                            .compositeOver(Color(0xFF0B0E14)).copy(alpha = baseAlpha),
                    ),
                ),
                blobA = Brush.radialGradient(
                    colors = listOf(animated.copy(alpha = 0.55f), Color.Transparent),
                    center = Offset(w * (0.25f + driftStep * 0.2f), h * 0.28f),
                    radius = w * 0.85f,
                ),
                blobB = Brush.radialGradient(
                    colors = listOf(Color(0xFF7C4DFF).copy(alpha = 0.35f), Color.Transparent),
                    center = Offset(w * (0.8f - driftStep * 0.25f), h * 0.72f),
                    radius = w * 0.7f,
                ),
            )
        }
    }

    // 登记为真毛玻璃采样源：播放页玻璃卡采样流体层模糊；
    // 自定义背景图时流体半透明，录制时把全 App 背景层垫在下面不丢底。
    // key 跟漂移档位/颜色走，只在画面真变时重录（约 8fps），不逐帧录。
    val parentBackdrop = LocalGlassBackdrop.current
    val backdropState = rememberGlassBackdropState()

    Box(modifier = modifier.fillMaxSize()) {
        Canvas(
            Modifier
                .fillMaxSize()
                .onSizeChanged { canvasSize = it }
                .captureGlassBackdrop(
                    state = backdropState,
                    key = listOf(driftStep, animated, baseAlpha, parentBackdrop?.recordedKey),
                    underlay = parentBackdrop,
                ),
        ) {
            val current = brushes ?: return@Canvas
            val w = size.width
            val h = size.height
            drawRect(brush = current.base)
            drawCircle(
                brush = current.blobA,
                radius = w * 0.85f,
                center = Offset(w * (0.25f + driftStep * 0.2f), h * 0.28f),
            )
            drawCircle(
                brush = current.blobB,
                radius = w * 0.7f,
                center = Offset(w * (0.8f - driftStep * 0.25f), h * 0.72f),
            )
        }
        CompositionLocalProvider(LocalGlassBackdrop provides backdropState) {
            content()
        }
    }
}

private data class FluidBrushes(
    val base: Brush,
    val blobA: Brush,
    val blobB: Brush,
)

/** 单程漂移时长（与旧 infiniteTransition 的 14s 一致） */
private const val DRIFT_PERIOD_MS = 14_000f

/** 漂移量化档数：14s / 112 ≈ 8fps 重绘，光斑步进约 0.2% 屏宽 */
private const val DRIFT_STEPS = 112
