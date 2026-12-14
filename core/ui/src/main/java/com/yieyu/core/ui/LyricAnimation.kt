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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yieyu.core.domain.util.LyricTiming
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay

/**
 * 逐字歌词平滑上色（沉浸歌词与播放页歌词窗共用）。
 *
 * 位置直接读播放页单一时钟 [positionState]（帧级外推+tick 校准，
 * 见 feature/player 的 rememberSmoothPositionState），与进度条/高亮行
 * 同一时钟源。旧实现在这里再用 Animatable 外推一层
 * （target+260ms / 520ms，外推速度只有一半），稳态滞后约 260ms，
 * 是「歌词比进度条慢半拍」的根源，已删除。
 * 只有这个叶子读时钟逐帧重组；每个字形按覆盖率在暗/亮色之间 lerp。
 *
 * 设置接线（读 tokens.settings，两处歌词面自动一致）：
 * - 羽化：字形簇切分 + 量宽累加定位，已唱边界开渐变窗口
 *   （见 LyricFeather，半宽默认字号/14，首字放宽尾字收窄），
 *   宽度 = lyricWordFeatherWidthPercent/100；关时覆盖率硬边；
 * - 波浪：开时按字块拆 FlowRow，唱到的字块 graphicsLayer 上浮再落回，
 *   不改布局尺寸、不触发整行重排；关时单 Text 原路径；
 * - 助唱：[backingRanges] 内的字符用 [backingColor] 上色（调用方按
 *   助唱标记开关决定传不传，关时传空表即普通上色）。
 */
@OptIn(ExperimentalLayoutApi::class)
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
    textAlign: TextAlign = TextAlign.Center,
    backingColor: Color? = null,
    backingRanges: List<IntRange> = emptyList(),
) {
    val settings = LocalYieYuTokens.current.settings
    val positionMs = positionState.value
    val featherFraction = when {
        settings.lyricWordFeatherEnabled ->
            settings.lyricWordFeatherWidthPercent / 100f
        else -> 0f
    }
    val waveEnabled = settings.lyricAnimationEnabled && settings.lyricWordWaveEnabled
    // 量宽缓存：键只有词表/字号/字体（量宽器随密度变），不含
    // positionMs——播放逐帧只按进度换色，绝不每帧重测整行
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val fontSizePx = with(density) { fontSize.toPx() }
    val layouts = remember(words, fontSize, fontFamily, measurer) {
        measureLyricWords(
            words = words,
            measurer = measurer,
            style = TextStyle(
                fontSize = fontSize,
                fontFamily = fontFamily,
                fontWeight = FontWeight.SemiBold,
            ),
        )
    }
    when {
        waveEnabled -> {
            val amplitudePx = fontSizePx * WAVE_AMPLITUDE_RATIO
            FlowRow(
                modifier = modifier,
                horizontalArrangement = when (textAlign) {
                    TextAlign.End -> Arrangement.End
                    TextAlign.Center -> Arrangement.Center
                    else -> Arrangement.Start
                },
                verticalArrangement = Arrangement.Top,
            ) {
                layouts.forEachIndexed { index, layout ->
                    val word = layout.word
                    val end = LyricTiming.wordEndMs(
                        startMs = word.startMs,
                        durationMs = word.durationMs,
                        nextStartMs = words.getOrNull(index + 1)?.startMs,
                    )
                    val progress = LyricTiming.wordProgress(positionMs, word.startMs, end)
                    Text(
                        // 空格换不换行空格：拆字块排版时词间空格不被行尾修剪吃掉
                        text = annotatedLyricWords(
                            layouts = listOf(layout),
                            words = words,
                            positionMs = positionMs,
                            active = activeColor,
                            dim = dimColor,
                            featherFraction = featherFraction,
                            fontSizePx = fontSizePx,
                            backingColor = backingColor,
                            backingRanges = backingRanges,
                            nonBreakingSpace = true,
                        ),
                        fontSize = fontSize,
                        lineHeight = lineHeight,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = fontFamily,
                        softWrap = false,
                        modifier = Modifier.graphicsLayer {
                            // 唱到上浮、唱完落回：正弦峰在字块中点，依次成波
                            translationY = -amplitudePx * sin(PI * progress).toFloat()
                        },
                    )
                }
            }
        }
        else -> {
            val text = remember(
                layouts, positionMs, activeColor, dimColor,
                featherFraction, fontSizePx, backingColor, backingRanges,
            ) {
                annotatedLyricWords(
                    layouts = layouts,
                    words = words,
                    positionMs = positionMs,
                    active = activeColor,
                    dim = dimColor,
                    featherFraction = featherFraction,
                    fontSizePx = fontSizePx,
                    backingColor = backingColor,
                    backingRanges = backingRanges,
                )
            }
            Text(
                text = text,
                fontSize = fontSize,
                lineHeight = lineHeight,
                fontWeight = FontWeight.SemiBold,
                fontFamily = fontFamily,
                textAlign = textAlign,
                modifier = modifier,
            )
        }
    }
}

/**
 * 按字形覆盖率插值上色（等宽兜底版）：无量宽器时每字形
 * 按 1 单位宽定位，羽化数学与量宽版（[annotatedLyricWords]）
 * 同口径。沉浸歌词/歌词窗走量宽版，迷你播放器走本版。
 * [backingRanges]（全文字符下标）内的字形改用 [backingColor]
 * 的亮/暗两档，助唱段与主唱段同进度、异色。
 */
fun wordedText(
    words: List<LyricWordUi>,
    positionMs: Long,
    active: Color,
    dim: Color,
    featherWidthFraction: Float = 0f,
    backingColor: Color? = null,
    backingRanges: List<IntRange> = emptyList(),
): AnnotatedString = annotatedLyricWords(
    layouts = equalWidthLyricWords(words),
    words = words,
    positionMs = positionMs,
    active = active,
    dim = dim,
    featherFraction = featherWidthFraction,
    fontSizePx = 1f,
    backingColor = backingColor,
    backingRanges = backingRanges,
)

/**
 * 量宽版逐字上色：已唱边界 = 词进度 × 词宽，在词内像素
 * 坐标上移动；每字形按 [lyricFeatherFactor] 覆盖率在
 * 未唱/已唱色之间插值，边界前后半宽内渐变不硬切。
 * [words] 只为取下一词起始推本词结束（时长未知时兜底）。
 */
private fun annotatedLyricWords(
    layouts: List<LyricWordLayout>,
    words: List<LyricWordUi>,
    positionMs: Long,
    active: Color,
    dim: Color,
    featherFraction: Float,
    fontSizePx: Float,
    backingColor: Color?,
    backingRanges: List<IntRange>,
    nonBreakingSpace: Boolean = false,
): AnnotatedString = buildAnnotatedString {
    layouts.forEach { layout ->
        val word = layout.word
        val wordIndex = layout.wordIndex
        val end = LyricTiming.wordEndMs(
            startMs = word.startMs,
            durationMs = word.durationMs,
            nextStartMs = words.getOrNull(wordIndex + 1)?.startMs,
        )
        val progress = LyricTiming.wordProgress(positionMs, word.startMs, end)
        val boundaryPx = progress * layout.widthPx
        layout.graphemes.forEach { grapheme ->
            val backing = backingColor?.takeIf {
                backingRanges.any { range -> grapheme.globalStartOffset in range }
            }
            val factor = lyricFeatherFactor(
                startPx = grapheme.startPx,
                widthPx = grapheme.widthPx,
                boundaryPx = boundaryPx,
                halfWidthPx = lyricFeatherHalfWidthPx(
                    fontSizePx = fontSizePx,
                    featherFraction = featherFraction,
                    indexInWord = grapheme.indexInWord,
                    graphemeCount = grapheme.graphemeCount,
                ),
            )
            withStyle(
                SpanStyle(
                    color = lerp(
                        backing?.copy(alpha = dim.alpha) ?: dim,
                        backing ?: active,
                        factor,
                    ),
                ),
            ) {
                append(
                    when {
                        nonBreakingSpace -> grapheme.text.replace(' ', '\u00A0')
                        else -> grapheme.text
                    },
                )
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
            val local = when {
                settings.lyricAnimationEnabled -> {
                    // 每个点错开一拍，呼吸幅度按强度缩放
                    val wave = 1f - abs(phase - i).coerceIn(0f, 1f)
                    0.35f + 0.65f * wave * intensity
                }
                else -> 0.6f
            }
            drawCircle(
                color = color.copy(alpha = local.coerceIn(0.15f, 1f)),
                radius = radius * (0.8f + 0.4f * local * intensity),
                center = Offset(size.width * (0.2f + 0.3f * i), size.height / 2f),
            )
        }
    }
}

/**
 * 入场动画：切歌时歌词整体淡入 + 轻微上浮，走 graphicsLayer 不触发重排。
 * 只对每个歌词面（[surface]）的每首歌演一次：分页 settled 时另一层
 * 不组合，翻回来是全新组合，旧实现每次翻页都重播淡入+上浮，
 * 与分页横滑叠加成歌词上下跳。已演记录按面保留在进程内
 * （同 RetainedListState 的导航级保留口径），切到别的歌再切回来
 * linesKey 已变、照常入场。
 */
@Composable
fun Modifier.lyricEntrance(linesKey: Any, surface: String = "lyrics"): Modifier {
    val settings = LocalYieYuTokens.current.settings
    val alreadyPlayed = LyricEntrancePlayed.lastKey(surface) == linesKey
    val progress = remember(linesKey, surface) {
        Animatable(if (alreadyPlayed) 1f else 0f)
    }
    LaunchedEffect(linesKey, surface, settings.lyricAnimationEnabled) {
        when {
            alreadyPlayed || !settings.lyricAnimationEnabled -> progress.snapTo(1f)
            else -> {
                LyricEntrancePlayed.markPlayed(surface, linesKey)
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
    }
    return this.graphicsLayer {
        alpha = progress.value
        translationY = (1f - progress.value) * 24f * settings.lyricAnimationIntensity
    }
}

/** 各歌词面最近一次已演入场的 linesKey（进程内保留，见 [lyricEntrance]） */
private object LyricEntrancePlayed {
    private val lastKeys = mutableMapOf<String, Any>()

    @Synchronized
    fun lastKey(surface: String): Any? = lastKeys[surface]

    @Synchronized
    fun markPlayed(surface: String, linesKey: Any) {
        lastKeys[surface] = linesKey
    }
}

/**
 * 歌词焦点层：景深模糊 + 透明度 + 缩放合并在一个
 * graphicsLayer 里（旧实现模糊一层、alpha/scale 又一层，每行两个离屏层）。
 *
 * 梯度（LyricTiming 分档）：当前行 blur=0/alpha=1/缩放略放大，
 * 邻行约 2.8dp/0.5，d2 约 5.5dp/0.35，d3 约 8dp，
 * 距离达到 lyricBlurDistanceLines 封顶 maxDp/0.25。
 * 换行时半径 Animatable 过渡（新当前行糊→清更快、旧行清→糊稍慢），
 * alpha/scale 由调用方以 State 传入，
 * 全部只在 graphicsLayer 阶段读取，不重组行内容。
 * 行位置与交错 ripple 在锚点列（LyricCenter），不在这里叠加。
 *
 * 帧预算：
 * - 半径量化到固定档位 [BLUR_TIERS_DP]，RenderEffect 全局按档缓存复用，
 *   对焦过渡中只在跨档时换 effect，不逐帧新建；
 * - 除当前行外全部真模糊，半径按距离分档封顶 maxDp：
 *   旧实现只给 d<=5，d>=6 突然变清晰——真机截图里远行可读、近行糊，
 *   梯度是反的。成本有界：LazyColumn 只组合可见行（约 9~13 行），
 *   远行共用同一档缓存 RenderEffect，不逐行新建；
 * - [holdRadius]（手动滚动浏览中）：lyricBrowseClearEnabled 开时
 *   半径清零全行清晰找词，停稳 3 秒恢复跟随后
 *   tween 回全梯度；关时手动滚动也保持梯度。当前行恒 0 不受影响；
 * - [instantRadius]（程序滚动跟随中）：等 ripple 级联延迟到点后
 *   半径直接落目标档，与行位移/透明度同口径出发，
 *   滚动动画期间不叠加对焦 tween 的逐帧 effect 切换；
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
    val rawTarget = when {
        enabled -> LyricTiming.depthBlurRadiusDp(
            distance = distance,
            maxDp = maxDp,
            falloff = settings.lyricDepthBlurFalloff,
            distanceLines = settings.lyricBlurDistanceLines,
        )
        else -> 0f
    }
    // 浏览清晰：手动滚动时清零；关掉则手动也保持梯度
    val effectiveTarget = when {
        holdRadius && settings.lyricBrowseClearEnabled -> 0f
        else -> rawTarget
    }
    val target = quantizeBlurTier(effectiveTarget)
    // 首次出现直接落在目标半径（入场动画负责淡入），之后换行才对焦过渡
    val radius = remember { Animatable(target) }
    LaunchedEffect(target, holdRadius, instantRadius, settings.lyricAnimationIntensity) {
        when {
            // 手动滚动中快速落到目标档（清零或保持梯度）；停稳后 tween 回去
            holdRadius -> radius.animateTo(
                targetValue = target,
                animationSpec = tween(durationMillis = 180),
            )
            // 程序跟随中：等 ripple 级联延迟到点再落档，
            // 与行位移/透明度同口径出发，不抢跑也不拖后
            instantRadius && settings.lyricAnimationEnabled -> {
                delay(
                    lyricRippleDelayMs(
                        distance = distance,
                        staggerDelayMs = settings.lyricStaggerDelayMs,
                        enabled = settings.lyricStaggerScrollEnabled,
                    ),
                )
                radius.snapTo(target)
            }
            instantRadius || !settings.lyricAnimationEnabled -> radius.snapTo(target)
            radius.value != target -> radius.animateTo(
                targetValue = target,
                animationSpec = tween(
                    // 糊→清（成为当前行）快一点，当前行尽快完全清晰；
                    // 清→糊慢一点，退场不抢眼
                    durationMillis = when {
                        target < radius.value ->
                            (260 * settings.lyricAnimationIntensity).toInt().coerceIn(120, 320)
                        else ->
                            (380 * settings.lyricAnimationIntensity).toInt().coerceIn(150, 480)
                    },
                    delayMillis = lyricRippleDelayMs(
                        distance = distance,
                        staggerDelayMs = settings.lyricStaggerDelayMs,
                        enabled = settings.lyricStaggerScrollEnabled,
                    ).toInt(),
                ),
            )
        }
    }
    val blurSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    return this.graphicsLayer {
        val radiusDp = quantizeBlurTier(radius.value)
        var layerAlpha = alpha.value
        var layerScale = scale.value
        when {
            blurSupported -> renderEffect =
                radiusDp.takeIf { it > 0f }?.let { blurEffectForTier(it) }
            maxDp > 0f && radiusDp > 0f -> {
                // 低版本降级：越「远」越淡、越小，模拟景深层次（不是真模糊）
                val fraction = (radiusDp / maxDp).coerceIn(0f, 1f)
                layerAlpha *= 1f - LOW_API_ALPHA_DROP * fraction
                layerScale *= 1f - LOW_API_SCALE_DROP * fraction
            }
            else -> Unit
        }
        this.alpha = layerAlpha
        scaleX = layerScale
        scaleY = layerScale
    }
}

/** 模糊半径档位（dp）：过渡中间值落档，effect 才能全局缓存、跨档才切换 */
private val BLUR_TIERS_DP = floatArrayOf(0f, 1.5f, 3f, 5f, 7.5f, 10f, 14f, 18f, 24f)

private fun quantizeBlurTier(radiusDp: Float): Float {
    // 卫语句：无模糊直接回 0，不进档位查找
    if (radiusDp <= 0f) return 0f
    val best = BLUR_TIERS_DP.minBy { abs(it - radiusDp) }
    // 最小非零档：目标半径很小（用户把 max 调低）时不要量化成 0 假装没模糊
    return when {
        best == 0f -> BLUR_TIERS_DP[1]
        else -> best
    }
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

/** 波浪上浮幅度（相对字号）：看得见起伏又不撞上一行 */
private const val WAVE_AMPLITUDE_RATIO = 0.22f

private const val LOW_API_ALPHA_DROP = 0.45f
private const val LOW_API_SCALE_DROP = 0.04f
