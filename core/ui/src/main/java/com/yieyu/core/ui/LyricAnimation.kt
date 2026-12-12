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
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yieyu.core.domain.util.LyricTiming
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign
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
 * 只有这个叶子读时钟逐帧重组；每个字符按自己的进度在暗/亮色之间 lerp。
 *
 * 设置接线（读 tokens.settings，两处歌词面自动一致）：
 * - 羽化：开时字符进度过 [LyricTiming.featherProgress] 柔化点亮边缘，
 *   宽度 = lyricWordFeatherWidthPercent/100；关时硬边线性；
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
    when {
        waveEnabled -> {
            val density = LocalDensity.current
            val amplitudePx = with(density) { fontSize.toPx() } * WAVE_AMPLITUDE_RATIO
            var charOffset = 0
            FlowRow(
                modifier = modifier,
                horizontalArrangement = when (textAlign) {
                    TextAlign.End -> Arrangement.End
                    TextAlign.Center -> Arrangement.Center
                    else -> Arrangement.Start
                },
                verticalArrangement = Arrangement.Top,
            ) {
                words.forEachIndexed { index, word ->
                    val wordRange = charOffset until charOffset + word.text.length
                    charOffset += word.text.length
                    val end = LyricTiming.wordEndMs(
                        startMs = word.startMs,
                        durationMs = word.durationMs,
                        nextStartMs = words.getOrNull(index + 1)?.startMs,
                    )
                    val progress = LyricTiming.wordProgress(positionMs, word.startMs, end)
                    val backing = backingColor?.takeIf {
                        backingRanges.any { range -> range overlaps wordRange }
                    }
                    Text(
                        // 空格换不换行空格：拆字块排版时词间空格不被行尾修剪吃掉
                        text = wordedText(
                            words = listOf(word.copy(text = word.text.replace(' ', '\u00A0'))),
                            positionMs = positionMs,
                            active = backing ?: activeColor,
                            dim = backing?.copy(alpha = dimColor.alpha) ?: dimColor,
                            featherWidthFraction = featherFraction,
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
                words, positionMs, activeColor, dimColor,
                featherFraction, backingColor, backingRanges,
            ) {
                wordedText(
                    words = words,
                    positionMs = positionMs,
                    active = activeColor,
                    dim = dimColor,
                    featherWidthFraction = featherFraction,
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

private infix fun IntRange.overlaps(other: IntRange): Boolean =
    first <= other.last && other.first <= last

/**
 * 按字符进度插值上色：唱到的字符渐亮，未唱的保持暗色。
 * [featherWidthFraction] > 0 时进度先过羽化柔化（点亮边缘渐变带）；
 * [backingRanges]（全文字符下标）内的字符改用 [backingColor] 的
 * 亮/暗两档，助唱段与主唱段同进度、异色。
 */
fun wordedText(
    words: List<LyricWordUi>,
    positionMs: Long,
    active: Color,
    dim: Color,
    featherWidthFraction: Float = 0f,
    backingColor: Color? = null,
    backingRanges: List<IntRange> = emptyList(),
): AnnotatedString = buildAnnotatedString {
    var charOffset = 0
    words.forEachIndexed { index, word ->
        val end = LyricTiming.wordEndMs(
            startMs = word.startMs,
            durationMs = word.durationMs,
            nextStartMs = words.getOrNull(index + 1)?.startMs,
        )
        val progress = LyricTiming.wordProgress(positionMs, word.startMs, end)
        word.text.forEachIndexed { charIndex, ch ->
            val backing = backingColor?.takeIf {
                backingRanges.any { range -> charOffset in range }
            }
            val charProgress = LyricTiming.featherProgress(
                LyricTiming.charProgress(progress, charIndex, word.text.length),
                featherWidthFraction,
            )
            withStyle(
                SpanStyle(
                    color = lerp(
                        backing?.copy(alpha = dim.alpha) ?: dim,
                        backing ?: active,
                        charProgress,
                    ),
                ),
            ) {
                append(ch)
            }
            charOffset++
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
 * 交错滚动的行级位移：换行时每行先按滚动方向偏移一小段，
 * 延迟 [distance] × staggerDelayMs（封顶 [STAGGER_MAX_STEPS] 步）
 * 后再 tween 落回 0——整列滚动照常同步，行与行之间依次跟上，
 * 形成错落。关掉（或动效总开关关/手动浏览中由调用方传 false）
 * 时恒 0、与整列同步。只走 graphicsLayer translationY，不重排。
 */
@Composable
fun rememberLyricStaggerOffset(
    activeIndex: Int,
    distance: Int,
    enabled: Boolean,
    staggerDelayMs: Int,
    scrollDurationMs: Int,
    amplitudePx: Float,
): State<Float> {
    val offset = remember { Animatable(0f) }
    var previousIndex by remember { mutableIntStateOf(activeIndex) }
    LaunchedEffect(activeIndex, enabled) {
        val direction = (activeIndex - previousIndex).sign
        previousIndex = activeIndex
        when {
            // 当前行不参与错落：它先被甩开再爬回中心，看着就是
            // 居中后又掉下去；错落只给邻行，当前行落点纹丝不动
            !enabled || direction == 0 || distance == 0 ->
                offset.animateTo(0f, tween(durationMillis = 220))
            else -> {
                // 起始位移与当前值连续：快歌换行间隔短于错落动画时，
                // 旧实现每行把已爬回大半的位移 snap 回满幅，邻行
                // 每行向下跳一截；现在只补到满幅、不回跳
                // 补到满幅也走动画不 snap：瞬间跳 14dp 是僵硬感来源之一
                offset.animateTo(
                    lyricStaggerStartOffset(offset.value, amplitudePx, direction),
                    tween(durationMillis = 140),
                )
                delay(distance.coerceIn(0, STAGGER_MAX_STEPS) * staggerDelayMs.toLong())
                offset.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = scrollDurationMs.coerceAtLeast(0)),
                )
            }
        }
    }
    return offset.asState()
}

/**
 * 交错位移的起始值：朝滚动方向补到满幅，但不越过当前值回跳——
 * 上一轮错落还没爬回 0 就换行时，从当前位移继续，避免邻行
 * 每行 snap 回满幅上下跳。方向反转（seek 回退）时当前值在
 * 反侧，直接落到新方向满幅。
 */
fun lyricStaggerStartOffset(
    currentPx: Float,
    amplitudePx: Float,
    direction: Int,
): Float = when {
    direction > 0 -> maxOf(currentPx, amplitudePx)
    direction < 0 -> minOf(currentPx, -amplitudePx)
    else -> 0f
}

/**
 * 歌词焦点层：景深模糊 + 透明度 + 缩放 + 交错位移合并在一个
 * graphicsLayer 里（旧实现模糊一层、alpha/scale 又一层，每行两个离屏层）。
 *
 * 梯度（LyricTiming 分档）：当前行 blur=0/alpha=1/缩放略放大，
 * 邻行约 2.8dp/0.5，d2 约 5.5dp/0.35，d3 约 8dp，
 * 距离达到 lyricBlurDistanceLines 封顶 maxDp/0.25。
 * 换行时半径 Animatable 过渡（新当前行糊→清更快、旧行清→糊稍慢），
 * alpha/scale/交错位移由调用方以 State 传入，
 * 全部只在 graphicsLayer 阶段读取，不重组行内容。
 *
 * 帧预算：
 * - 半径量化到固定档位 [BLUR_TIERS_DP]，RenderEffect 全局按档缓存复用，
 *   对焦过渡中只在跨档时换 effect，不逐帧新建；
 * - 除当前行外全部真模糊，半径按距离分档封顶 maxDp：
 *   旧实现只给 d<=5，d>=6 突然变清晰——真机截图里远行可读、近行糊，
 *   梯度是反的。成本有界：LazyColumn 只组合可见行（约 9~13 行），
 *   远行共用同一档缓存 RenderEffect，不逐行新建；
 * - [holdRadius]（手动滚动浏览中）：lyricBrowseClearEnabled 开时
 *   半径清零全行清晰找词，停稳 3 秒恢复跟随（LyricFollow）后
 *   tween 回全梯度；关时手动滚动也保持梯度。当前行恒 0 不受影响；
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
    staggerOffset: State<Float>? = null,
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
        translationY = staggerOffset?.value ?: 0f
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

/** 交错延迟封顶步数：远行不无限等，整列节奏不拖沓 */
private const val STAGGER_MAX_STEPS = 8

private const val LOW_API_ALPHA_DROP = 0.45f
private const val LOW_API_SCALE_DROP = 0.04f
