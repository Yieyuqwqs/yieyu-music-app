package com.yieyu.core.ui

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yieyu.core.domain.util.LyricTiming
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 逐字歌词平滑上色（沉浸歌词与播放页歌词窗共用）。
 *
 * 位置直接读播放页单一时钟 [positionState]（帧级外推+tick 校准，
 * 见 feature/player 的 rememberSmoothPositionState），与进度条/高亮行
 * 同一时钟源。旧实现在这里再用 Animatable 外推一层
 * （target+260ms / 520ms，外推速度只有一半），稳态滞后约 260ms，
 * 是「歌词比进度条慢半拍」的根源，已删除。
 * 只有这个叶子读时钟逐帧重组；每个字符按自己的进度在暗/亮色之间 lerp。
 */
@Composable
fun WordByWordText(
    words: List<LyricWordUi>,
    positionState: State<Long>,
    activeColor: Color,
    dimColor: Color,
    fontSize: TextUnit = 22.sp,
    lineHeight: TextUnit = 30.sp,
    fontFamily: FontFamily? = null,
    modifier: Modifier = Modifier,
) {
    val positionMs = positionState.value
    val text = remember(words, positionMs, activeColor, dimColor) {
        wordedText(words, positionMs, activeColor, dimColor)
    }
    Text(
        text = text,
        fontSize = fontSize,
        lineHeight = lineHeight,
        fontWeight = FontWeight.SemiBold,
        fontFamily = fontFamily,
        textAlign = TextAlign.Center,
        modifier = modifier,
    )
}

/** 按字符进度插值上色：唱到的字符渐亮，未唱的保持暗色 */
fun wordedText(
    words: List<LyricWordUi>,
    positionMs: Long,
    active: Color,
    dim: Color,
): AnnotatedString = buildAnnotatedString {
    words.forEachIndexed { index, word ->
        val end = LyricTiming.wordEndMs(
            startMs = word.startMs,
            durationMs = word.durationMs,
            nextStartMs = words.getOrNull(index + 1)?.startMs,
        )
        val progress = LyricTiming.wordProgress(positionMs, word.startMs, end)
        word.text.forEachIndexed { charIndex, ch ->
            val charProgress = LyricTiming.charProgress(progress, charIndex, word.text.length)
            withStyle(SpanStyle(color = lerp(dim, active, charProgress))) {
                append(ch)
            }
        }
    }
}

/**
 * 间奏呼吸点：三个点依次呼吸，强度随动效设置缩放。
 * 动效关掉时静态显示（仍告诉用户「间奏中」，只是不动）。
 */
@Composable
fun InterludeDots(
    color: Color,
    modifier: Modifier = Modifier,
) {
    val settings = LocalYieYuTokens.current.settings
    val intensity = settings.lyricAnimationIntensity
    val transition = rememberInfiniteTransition(label = "interlude")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 3f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1_500),
            repeatMode = RepeatMode.Restart,
        ),
        label = "interlude-phase",
    )
    Canvas(modifier = modifier.size(width = 54.dp, height = 18.dp)) {
        val radius = size.height * 0.22f
        repeat(3) { i ->
            val local = if (settings.lyricAnimationEnabled) {
                // 每个点错开一拍，呼吸幅度按强度缩放
                val wave = 1f - abs(phase - i).coerceIn(0f, 1f)
                0.35f + 0.65f * wave * intensity
            } else {
                0.6f
            }
            drawCircle(
                color = color.copy(alpha = local.coerceIn(0.15f, 1f)),
                radius = radius * (0.8f + 0.4f * local * intensity),
                center = Offset(size.width * (0.2f + 0.3f * i), size.height / 2f),
            )
        }
    }
}

/** 入场动画：切歌时歌词整体淡入 + 轻微上浮，走 graphicsLayer 不触发重排 */
@Composable
fun Modifier.lyricEntrance(linesKey: Any): Modifier {
    val settings = LocalYieYuTokens.current.settings
    val progress = remember(linesKey) { Animatable(0f) }
    LaunchedEffect(linesKey, settings.lyricAnimationEnabled) {
        if (!settings.lyricAnimationEnabled) {
            progress.snapTo(1f)
        } else {
            progress.snapTo(0f)
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = (420 * settings.lyricAnimationIntensity)
                        .toInt().coerceAtLeast(120),
                ),
            )
        }
    }
    return this.graphicsLayer {
        alpha = progress.value
        translationY = (1f - progress.value) * 24f * settings.lyricAnimationIntensity
    }
}

/**
 * 歌词焦点层：景深模糊 + 透明度 + 缩放合并在一个 graphicsLayer 里
 * （旧实现模糊一层、alpha/scale 又一层，每行两个离屏层）。
 *
 * 梯度（LyricTiming 分档）：当前行 blur=0/alpha=1/缩放略放大，
 * 邻行约 2.8dp/0.5，d2 约 5.5dp/0.35，d3 约 8dp，d>=4 封顶 maxDp/0.25。
 * 换行时半径 Animatable 过渡（新当前行糊→清更快、旧行清→糊稍慢），
 * alpha/scale 由调用方 animateFloatAsState 以 State 传入，
 * 三者都只在 graphicsLayer 阶段读取，不重组行内容。
 *
 * 帧预算：
 * - 半径量化到固定档位 [BLUR_TIERS_DP]，RenderEffect 全局按档缓存复用，
 *   对焦过渡中只在跨档时换 effect，不逐帧新建；
 * - 除当前行外全部真模糊，半径按距离分档封顶 maxDp（d>=4 共用最大档）：
 *   旧实现只给 d<=5，d>=6 突然变清晰——真机截图里远行可读、近行糊，
 *   梯度是反的。成本有界：LazyColumn 只组合可见行（约 9~13 行），
 *   远行共用同一档缓存 RenderEffect，不逐行新建；
 * - [holdRadius]（手动滚动中）：半径临时压到 [MANUAL_SCROLL_MAX_BLUR_DP]
 *   以内方便找行，停稳后 tween 恢复全梯度；当前行恒 0 不受影响；
 * - [instantRadius]（程序滚动跟随中）：半径直接落目标档，
 *   滚动动画期间不叠加对焦 tween 的逐帧 effect 切换，alpha/scale 仍平滑；
 * - 真模糊走 RenderEffect（API 31+）；24~30 如实降级为透明度+缩放补偿。
 */
@Composable
fun Modifier.lyricFocusLayer(
    distance: Int,
    alpha: State<Float>,
    scale: State<Float>,
    holdRadius: Boolean = false,
    instantRadius: Boolean = false,
): Modifier {
    val settings = LocalYieYuTokens.current.settings
    val enabled = settings.lyricAnimationEnabled && settings.lyricDepthBlurEnabled
    val maxDp = settings.lyricDepthBlurMaxDp
    val rawTarget = if (enabled) {
        LyricTiming.depthBlurRadiusDp(distance, maxDp, settings.lyricDepthBlurFalloff)
    } else {
        0f
    }
    // 手动滚动找行时临时减弱（不全清：全清再糊回去是可见跳变），停稳恢复
    val effectiveTarget = if (holdRadius) {
        minOf(rawTarget, MANUAL_SCROLL_MAX_BLUR_DP)
    } else {
        rawTarget
    }
    val target = quantizeBlurTier(effectiveTarget)
    // 首次出现直接落在目标半径（入场动画负责淡入），之后换行才对焦过渡
    val radius = remember { Animatable(target) }
    LaunchedEffect(target, holdRadius, instantRadius, settings.lyricAnimationIntensity) {
        when {
            // 手动滚动中快速落到减弱档；停稳后 target 恢复全梯度再 tween 回去
            holdRadius -> radius.animateTo(
                targetValue = target,
                animationSpec = tween(durationMillis = 180),
            )
            instantRadius || !settings.lyricAnimationEnabled -> radius.snapTo(target)
            radius.value != target -> radius.animateTo(
                targetValue = target,
                animationSpec = tween(
                    // 糊→清（成为当前行）快一点，当前行尽快完全清晰；
                    // 清→糊慢一点，退场不抢眼
                    durationMillis = if (target < radius.value) {
                        (260 * settings.lyricAnimationIntensity).toInt().coerceIn(120, 320)
                    } else {
                        (380 * settings.lyricAnimationIntensity).toInt().coerceIn(150, 480)
                    },
                ),
            )
        }
    }
    val blurSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    return this.graphicsLayer {
        val radiusDp = quantizeBlurTier(radius.value)
        var layerAlpha = alpha.value
        var layerScale = scale.value
        if (blurSupported) {
            renderEffect = if (radiusDp > 0f) blurEffectForTier(radiusDp) else null
        } else if (maxDp > 0f && radiusDp > 0f) {
            // 低版本降级：越「远」越淡、越小，模拟景深层次（不是真模糊）
            val fraction = (radiusDp / maxDp).coerceIn(0f, 1f)
            layerAlpha *= 1f - LOW_API_ALPHA_DROP * fraction
            layerScale *= 1f - LOW_API_SCALE_DROP * fraction
        }
        this.alpha = layerAlpha
        scaleX = layerScale
        scaleY = layerScale
    }
}

/** 模糊半径档位（dp）：过渡中间值落档，effect 才能全局缓存、跨档才切换 */
private val BLUR_TIERS_DP = floatArrayOf(0f, 1.5f, 3f, 5f, 7.5f, 10f, 14f, 18f, 24f)

private fun quantizeBlurTier(radiusDp: Float): Float {
    if (radiusDp <= 0f) return 0f
    var best = BLUR_TIERS_DP[0]
    var bestDiff = Float.MAX_VALUE
    for (tier in BLUR_TIERS_DP) {
        val diff = abs(tier - radiusDp)
        if (diff < bestDiff) {
            bestDiff = diff
            best = tier
        }
    }
    // 最小非零档：目标半径很小（用户把 max 调低）时不要量化成 0 假装没模糊
    return if (best == 0f) BLUR_TIERS_DP[1] else best
}

/**
 * RenderEffect 全局缓存：档位 × 密度最多几十个实例全 App 共用。
 * 旧实现每行一个 remember 缓存，7 行各建一份相同半径的 effect。
 * 只在主线程（graphicsLayer 阶段）访问。
 */
private val blurEffectCache = mutableMapOf<Int, androidx.compose.ui.graphics.RenderEffect>()

private fun androidx.compose.ui.graphics.GraphicsLayerScope.blurEffectForTier(
    radiusDp: Float,
): androidx.compose.ui.graphics.RenderEffect {
    val radiusPx = radiusDp.dp.toPx()
    val key = radiusPx.roundToInt()
    return blurEffectCache.getOrPut(key) {
        AndroidRenderEffect.createBlurEffect(
            key.toFloat(),
            key.toFloat(),
            Shader.TileMode.CLAMP,
        ).asComposeRenderEffect()
    }
}

/** 手动滚动时模糊上限（dp）：邻行梯度保留，远行从封顶降到可辨认 */
private const val MANUAL_SCROLL_MAX_BLUR_DP = 3f
private const val LOW_API_ALPHA_DROP = 0.45f
private const val LOW_API_SCALE_DROP = 0.04f
