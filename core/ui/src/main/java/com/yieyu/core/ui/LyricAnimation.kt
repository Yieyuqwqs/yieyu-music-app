package com.yieyu.core.ui

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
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
 * - 位置在两次状态更新之间用 Animatable 线性插值，
 *   不跟着 positionMs 的更新节拍一跳一跳；
 * - 每个字符按自己的进度在暗/亮色之间 lerp，不是整字跳变；
 * - 只有这个叶子节点读动画值重组，整页不逐帧重组。
 *
 * 动效关掉时直接按 positionMs 静态上色（仍逐字，但不插值）。
 */
@Composable
fun WordByWordText(
    words: List<LyricWordUi>,
    positionMs: Long,
    isPlaying: Boolean,
    activeColor: Color,
    dimColor: Color,
    fontSize: TextUnit = 22.sp,
    lineHeight: TextUnit = 30.sp,
    fontFamily: FontFamily? = null,
    modifier: Modifier = Modifier,
) {
    val settings = LocalYieYuTokens.current.settings
    val animated = settings.lyricAnimationEnabled && isPlaying
    val smooth = remember { Animatable(positionMs.toFloat()) }

    LaunchedEffect(positionMs, animated) {
        if (!animated) {
            smooth.snapTo(positionMs.toFloat())
            return@LaunchedEffect
        }
        val target = positionMs.toFloat()
        if (abs(smooth.value - target) > SEEK_SNAP_MS) {
            // seek / 切歌：直接落点，不从旧位置滑过去
            smooth.snapTo(target)
        } else {
            // 向下一个更新点外推一小段，抵消状态更新的节拍感
            smooth.animateTo(
                targetValue = target + EXTRAPOLATE_MS,
                animationSpec = tween(
                    durationMillis = (EXTRAPOLATE_MS * 2).toInt(),
                    easing = LinearEasing,
                ),
            )
        }
    }

    val text = remember(words, smooth.value, activeColor, dimColor) {
        wordedText(words, smooth.value.toLong(), activeColor, dimColor)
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
 * 歌词景深模糊：当前行清晰，非当前行按行距逐级模糊，像相机对焦。
 *
 * - 半径曲线在 domain 纯函数 [LyricTiming.depthBlurRadiusDp]，设置里可调
 *   开关 / 最大半径 / 衰减强度；动效总开关关掉时一并关；
 * - 换行时半径用 Animatable 过渡（新当前行糊→清、旧行清→糊），
 *   动画值只在 graphicsLayer 阶段读取，不重组整页、只动这一行叶子节点；
 * - 真模糊走 RenderEffect（API 31+）；24~30 没有真模糊，如实降级为
 *   透明度 + 轻微缩放补偿，不假装有模糊；
 * - [suppressed]（手动滚动中）时临时取消模糊方便看清，停稳后恢复；
 * - 帧预算：滚动中半径 **snap 到 0 不 tween**（滚动帧里跑对焦动画纯浪费，
 *   还会让行在滑动时糊成一团）；半径量化到 0.5dp 档、RenderEffect 按档缓存，
 *   不逐帧新建；只有距离 ≤3 的行真模糊，更远的行靠透明度衰减分层。
 */
@Composable
fun Modifier.lyricDepthBlur(distance: Int, suppressed: Boolean = false): Modifier {
    val settings = LocalYieYuTokens.current.settings
    val enabled = settings.lyricAnimationEnabled && settings.lyricDepthBlurEnabled
    val maxDp = settings.lyricDepthBlurMaxDp
    val rawTarget = if (enabled && !suppressed && distance <= MAX_BLUR_DISTANCE) {
        LyricTiming.depthBlurRadiusDp(distance, maxDp, settings.lyricDepthBlurFalloff)
    } else {
        0f
    }
    // 半径量化到 0.5dp：对焦过渡的中间值也落档，RenderEffect 才能缓存复用
    val target = (rawTarget * 2f).roundToInt() / 2f
    // 首次出现直接落在目标半径（入场动画负责淡入），之后换行才对焦过渡
    val radius = remember { Animatable(target) }
    LaunchedEffect(target, suppressed, settings.lyricAnimationIntensity) {
        when {
            // 滚动中：立刻 snap 清晰，不 tween——手指在滑时对焦动画只会拖帧
            suppressed -> radius.snapTo(0f)
            radius.value != target -> radius.animateTo(
                targetValue = target,
                animationSpec = tween(
                    durationMillis = (450 * settings.lyricAnimationIntensity)
                        .toInt().coerceIn(150, 600),
                ),
            )
        }
    }
    val blurSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    // 量化半径(px) -> RenderEffect 缓存：同一档反复用，不逐帧 createBlurEffect
    val effectCache = remember { mutableMapOf<Int, androidx.compose.ui.graphics.RenderEffect>() }
    return this.graphicsLayer {
        // 动画中间值同样量化，draw 阶段只读档位、命中缓存
        val radiusDp = (radius.value * 2f).roundToInt() / 2f
        if (blurSupported) {
            renderEffect = if (radiusDp > MIN_VISIBLE_BLUR_DP) {
                val radiusPx = radiusDp.dp.toPx()
                val key = radiusPx.roundToInt()
                effectCache.getOrPut(key) {
                    AndroidRenderEffect.createBlurEffect(
                        key.toFloat(),
                        key.toFloat(),
                        Shader.TileMode.CLAMP,
                    ).asComposeRenderEffect()
                }
            } else {
                null
            }
        } else if (maxDp > 0f && radiusDp > 0f) {
            // 低版本降级：越「远」越淡、越小，模拟景深层次（不是真模糊）
            val fraction = (radiusDp / maxDp).coerceIn(0f, 1f)
            alpha = 1f - LOW_API_ALPHA_DROP * fraction
            val compensationScale = 1f - LOW_API_SCALE_DROP * fraction
            scaleX = compensationScale
            scaleY = compensationScale
        }
    }
}

/** 真模糊只给当前行附近 3 行；更远的行 RenderEffect 成本不值，靠透明度分层 */
private const val MAX_BLUR_DISTANCE = 3
private const val MIN_VISIBLE_BLUR_DP = 0.1f
private const val LOW_API_ALPHA_DROP = 0.45f
private const val LOW_API_SCALE_DROP = 0.04f

private const val EXTRAPOLATE_MS = 260f
private const val SEEK_SNAP_MS = 1_500f
