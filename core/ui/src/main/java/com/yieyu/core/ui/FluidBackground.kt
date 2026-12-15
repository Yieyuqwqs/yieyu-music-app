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

/** 按封面主色渲染的流体背景：两团缓慢流动的光斑 + 深色底。参考 Apple Music 播放页的取色流体思路（自行实现，
 * 无第三方渲染库）。 */
@Composable
fun FluidBackground(
    coverColor: Color,
    modifier: Modifier = Modifier,
    isPlaying: Boolean = true,
    /** 封面图（保留参数兼容调用方；背景不模糊，不再铺封面） */
    coverUrl: String? = null,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val animated by animateColorAsState(targetValue = coverColor, animationSpec = tween(900), label = "fluid")

    val drift = remember { Animatable(0f) }
    var driftTarget by remember { mutableFloatStateOf(1f) }
    LaunchedEffect(isPlaying) {
        isPlaying.takeIf { it } ?: return@LaunchedEffect
        // 往返漂移；暂停时本 effect 被取消，Animatable 停在当前值，
        // 恢复时按剩余距离比例续跑同一方向，不跳变、不反向。
        while (true) {
            // 到达端点先翻向再按全程距离续跑，与原 continue 重算等价
            val distance = abs(driftTarget - drift.value).takeIf { it >= 0.001f }
                ?: run {
                    driftTarget = 1f - driftTarget
                    abs(driftTarget - drift.value)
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

    // 播放页背景三档根布局 AppBackground 在下层，顺序：静态层→视频层→scrim→本页内容；
    // 本层是播放页唯一的全屏底：透出视频壁纸设了视频且开关开：不铺底色，只留一层轻纱scrim 色。
    val tokens = LocalYieYuTokens.current
    val showVideoWallpaper = tokens.playerShowsVideoWallpaper
    // 背景不模糊（夜雨拍板）：只歌词字体做景深模糊羽化，播放页背景不再铺封面真模糊。
    val baseAlpha = when {
        showVideoWallpaper -> 0f
        tokens.hasBackgroundImage -> 0.18f
        else -> 1f
    }
    // 透视频时光斑只留氛围、不抢画面；其余两档保持原强度，UI 不降质
    val blobScale = listOf(1f, VIDEO_BLOB_SCALE)[showVideoWallpaper.compareTo(false)]
    val veilColor = tokens.scrimColor

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val brushes = remember(animated, baseAlpha, blobScale, veilColor, canvasSize, driftStep) {
        canvasSize.takeIf { it != IntSize.Zero }?.let { size ->
            val w = size.width.toFloat()
            val h = size.height.toFloat()
            FluidBrushes(
                base = Brush.verticalGradient(
                    (baseAlpha == 0f).takeIf { it }?.let {
                        // 透视频档：底色全透明，只叠轻纱（上/下略厚、
                        // 中间略薄，顶栏与控制区文字底更稳，封面区更透）
                        listOf(
                            veilColor.copy(alpha = VIDEO_VEIL_ALPHA),
                            veilColor.copy(alpha = VIDEO_VEIL_ALPHA * 0.6f),
                            veilColor.copy(alpha = VIDEO_VEIL_ALPHA),
                        )
                    } ?: listOf(
                        animated.copy(alpha = 0.55f)
                            .compositeOver(Color(0xFF10131A))
                            .copy(alpha = baseAlpha),
                        Color(0xFF0B0E14).copy(alpha = baseAlpha),
                        animated.copy(alpha = 0.35f)
                            .compositeOver(Color(0xFF0B0E14))
                            .copy(alpha = baseAlpha),
                    ),
                ),
                blobA = Brush.radialGradient(
                    colors = listOf(
                        animated.copy(alpha = 0.55f * blobScale),
                        Color.Transparent,
                    ),
                    center = Offset(w * (0.25f + driftStep * 0.2f), h * 0.28f),
                    radius = w * 0.85f,
                ),
                blobB = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFF7C4DFF).copy(alpha = 0.35f * blobScale),
                        Color.Transparent,
                    ),
                    center = Offset(w * (0.8f - driftStep * 0.25f), h * 0.72f),
                    radius = w * 0.7f,
                ),
            )
        }
    }

    // 登记为真毛玻璃采样源：播放页玻璃卡采样流体层模糊；自定义背景图时流体半透明，
    // 录制时把全 App 背景层垫在下面不丢底。key 跟漂移档位/颜色走，只在画面真变时重录（约 8fps），不逐帧录。
    val parentBackdrop = LocalGlassBackdrop.current
    val backdropState = rememberGlassBackdropState()

    Box(modifier = modifier.fillMaxSize()) {
        Canvas(
            Modifier
                .fillMaxSize()
                .onSizeChanged { canvasSize = it }
                .captureGlassBackdrop(
                    state = backdropState,
                    key = listOf(driftStep, animated, baseAlpha, blobScale, parentBackdrop?.recordedKey),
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

/** 透视频档轻纱 alpha：叠在根布局 scrim 之上，只补动态亮帧的对比度余量 */
private const val VIDEO_VEIL_ALPHA = 0.12f

/** 透视频档光斑强度倍率：保留封面取色氛围，但不盖住视频动态 */
private const val VIDEO_BLOB_SCALE = 0.35f

/** 单程漂移时长（与旧 infiniteTransition 的 14s 一致） */
private const val DRIFT_PERIOD_MS = 14_000f

/** 漂移量化档数：14s / 112 ≈ 8fps 重绘，光斑步进约 0.2% 屏宽 */
private const val DRIFT_STEPS = 112
