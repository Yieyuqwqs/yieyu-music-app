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
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import android.os.Build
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
    /** 封面图：无自定义壁纸时铺满并真模糊作背景（景深不只糊歌词） */
    coverUrl: String? = null,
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

    // 播放页背景三档（根布局 AppBackground 在下层，顺序：静态层→
    // 视频层→scrim→本页内容；本层是播放页唯一的全屏底）：
    // - 透出视频壁纸（设了视频且开关开）：不铺底色，只留一层轻纱
    //   （scrim 色，压住视频亮帧）+ 淡光斑，视频动态直接透出来；
    //   可读性靠根布局 scrim（下限+海报亮度兜底）+ 轻纱 + 文字阴影。
    // - 自定义背景图：半透明底 + 光斑，图片透出来（原行为不变）。
    // - 都没设：原来的不透明封面取色流体底。
    // 此前这里只认 hasBackgroundImage：设视频会清掉图片路径，
    // 于是恒走不透明档，根布局视频层被整页盖死——播放页看不到视频。
    val tokens = LocalYieYuTokens.current
    val showVideoWallpaper = tokens.playerShowsVideoWallpaper
    val coverBlurActive = !showVideoWallpaper && !tokens.hasBackgroundImage &&
        !coverUrl.isNullOrBlank() && tokens.settings.lyricAnimationEnabled &&
        tokens.settings.lyricDepthBlurEnabled
    val baseAlpha = when {
        showVideoWallpaper -> 0f
        tokens.hasBackgroundImage -> 0.18f
        // 封面模糊层在下：流体底降透明，模糊背景透出来而不是被盖死
        coverBlurActive -> 0.45f
        else -> 1f
    }
    // 透视频时光斑只留氛围、不抢画面；其余两档保持原强度，UI 不降质
    val blobScale = if (showVideoWallpaper) VIDEO_BLOB_SCALE else 1f
    val veilColor = tokens.scrimColor

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val brushes = remember(animated, baseAlpha, blobScale, veilColor, canvasSize, driftStep) {
        if (canvasSize == IntSize.Zero) {
            null
        } else {
            val w = canvasSize.width.toFloat()
            val h = canvasSize.height.toFloat()
            FluidBrushes(
                base = Brush.verticalGradient(
                    if (baseAlpha == 0f) {
                        // 透视频档：底色全透明，只叠轻纱（上/下略厚、
                        // 中间略薄，顶栏与控制区文字底更稳，封面区更透）
                        listOf(
                            veilColor.copy(alpha = VIDEO_VEIL_ALPHA),
                            veilColor.copy(alpha = VIDEO_VEIL_ALPHA * 0.6f),
                            veilColor.copy(alpha = VIDEO_VEIL_ALPHA),
                        )
                    } else {
                        listOf(
                            animated.copy(alpha = 0.55f)
                                .compositeOver(Color(0xFF10131A))
                                .copy(alpha = baseAlpha),
                            Color(0xFF0B0E14).copy(alpha = baseAlpha),
                            animated.copy(alpha = 0.35f)
                                .compositeOver(Color(0xFF0B0E14))
                                .copy(alpha = baseAlpha),
                        )
                    },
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

    // 登记为真毛玻璃采样源：播放页玻璃卡采样流体层模糊；
    // 自定义背景图时流体半透明，录制时把全 App 背景层垫在下面不丢底。
    // key 跟漂移档位/颜色走，只在画面真变时重录（约 8fps），不逐帧录。
    val parentBackdrop = LocalGlassBackdrop.current
    val backdropState = rememberGlassBackdropState()

    // 背景真模糊：封面铺满 + RenderEffect 模糊（API31+），半径随
    // 歌词景深设置（开关关 = 不糊、只剩流体底，所见即所得）；
    // 自定义图/视频壁纸时不叠封面，尊重用户壁纸（图本身已按
    // blurRadiusDp 在根布局模糊，流体层已降透明让它透出）。
    val lyricBlur = tokens.settings
    val coverBlurDp = when {
        showVideoWallpaper || tokens.hasBackgroundImage -> 0f
        lyricBlur.lyricAnimationEnabled && lyricBlur.lyricDepthBlurEnabled ->
            (lyricBlur.lyricDepthBlurMaxDp * 4f).coerceIn(16f, 64f)
        else -> 0f
    }
    Box(modifier = modifier.fillMaxSize()) {
        when {
            coverBlurDp > 0f && !coverUrl.isNullOrBlank() -> {
                AsyncImage(
                    model = coverUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        // 放大盖住模糊边缘的透明渗入，不露白边
                        .graphicsLayer { scaleX = 1.25f; scaleY = 1.25f }
                        .then(
                            when {
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                                    Modifier.blur(coverBlurDp.dp)
                                else -> Modifier
                            },
                        ),
                )
                // 压一层 scrim 保文字对比度（低版本无真模糊时更厚）
                Canvas(Modifier.fillMaxSize()) {
                    drawRect(
                        veilColor.copy(
                            alpha = when {
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> 0.35f
                                else -> 0.72f
                            },
                        ),
                    )
                }
            }
            else -> Unit
        }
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
