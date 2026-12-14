package com.yieyu.core.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import com.yieyu.core.domain.model.LyricEffects
import com.yieyu.core.domain.model.LyricFuriganaMode
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.LyricLineKind
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.model.lyricEffects
import com.yieyu.core.domain.util.DuetAssignment
import com.yieyu.core.domain.util.DuetLyrics
import com.yieyu.core.domain.util.DuetVoice
import com.yieyu.core.domain.util.LyricAnnotations
import com.yieyu.core.domain.util.PinyinAnnotator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 歌词显示开关的统一判定（沉浸歌词 / 播放页歌词窗共用）：
 * 原词/译文/罗马音显隐与顺序、拼音、合唱双色、振假名、助唱标记、
 * 双击切换都在 ThemeSettings 里，这里一次算成策略，
 * 行组件只管按策略画。判定依据见 domain，UI 文案如实标注。
 */
class LyricDisplayState(
    /** 实际渲染的行种类（已按开关过滤、按用户顺序排好；恒非空） */
    val lineKinds: List<LyricLineKind>,
    val showPinyin: Boolean,
    val furiganaMode: LyricFuriganaMode,
    val backingMarkerEnabled: Boolean,
    val doubleTapToggleEnabled: Boolean,
    /** 合唱判定结果；开关关或识别不出双人时为 null（不上色不改对齐） */
    val duet: DuetAssignment?,
    /** 第二声部颜色（强调色色相旋转派生，与第一声部明显区分） */
    val secondVoiceColor: Color,
) {
    fun voiceAt(index: Int): DuetVoice =
        duet?.voices?.getOrNull(index) ?: DuetVoice.BOTH

    /** 双色生效时去掉行首演唱标记（标记是判定依据，不是歌词正文） */
    fun displayText(index: Int, text: String): String = when {
        duet != null -> DuetLyrics.stripMarker(text)
        else -> text
    }
}

/**
 * 逐字两色（已唱/未唱）唯一解析处：用户自主调色优先，
 * 没选时已唱跟随 [highlight]/强调色、未唱跟随正文色弱化（旧行为）。
 * 选色原样渲染不修正、不叠 alpha——预览里看到什么颜色，歌词就是什么颜色。
 */
data class LyricWordColors(val sung: Color, val unsung: Color)

fun LyricEffects.lyricWordColors(
    accent: Color,
    onBackground: Color,
    highlight: Color? = null,
    unsungDimAlpha: Float = 0.45f,
): LyricWordColors = LyricWordColors(
    sung = sungColorArgb?.let(::Color) ?: highlight ?: accent,
    unsung = unsungColorArgb?.let(::Color)
        ?: onBackground.copy(alpha = unsungDimAlpha),
)

/** 设置页预览等仍持 ThemeSettings 的入口：委托 effects 版，不双口径 */
fun ThemeSettings.lyricWordColors(
    accent: Color,
    onBackground: Color,
    highlight: Color? = null,
    unsungDimAlpha: Float = 0.45f,
): LyricWordColors = lyricEffects()
    .lyricWordColors(accent, onBackground, highlight, unsungDimAlpha)

/**
 * 行种类策略表：顺序来自 lyricLineOrder，显隐来自三开关。
 * 三类全关时至少显原词——整行空白比违背开关更糟，设置页文案同口径。
 */
fun resolveLyricLineKinds(settings: ThemeSettings): List<LyricLineKind> {
    val enabled = mapOf(
        LyricLineKind.ORIGINAL to settings.lyricOriginalEnabled,
        LyricLineKind.TRANSLATION to settings.lyricTranslationEnabled,
        LyricLineKind.ROMA to settings.lyricRomaEnabled,
    )
    val ordered = settings.lyricLineOrder.distinct()
        .filter { kind -> enabled[kind] == true }
    return ordered.ifEmpty { listOf(LyricLineKind.ORIGINAL) }
}

@Composable
fun rememberLyricDisplay(
    lines: List<LyricLineUi>,
    artist: String,
): LyricDisplayState {
    val tokens = LocalYieYuTokens.current
    val settings = tokens.settings

    // 拼音表首次开启时在后台预热解析，行组件组合时不再卡首帧
    LaunchedEffect(settings.lyricPinyinEnabled) {
        when {
            settings.lyricPinyinEnabled ->
                withContext(Dispatchers.Default) { PinyinAnnotator.pinyinOf('爱') }
            else -> Unit
        }
    }

    val duet = remember(lines, artist, settings.lyricDuetEnabled) {
        when {
            settings.lyricDuetEnabled -> DuetLyrics.classify(
                lines.map { LyricLine(it.timeMs, it.text) },
                artist,
            ).takeIf { it.isDuet }
            else -> null
        }
    }
    val secondVoiceColor = remember(settings.accentArgb, tokens.darkText) {
        Color(DuetLyrics.secondVoiceArgb(settings.accentArgb, tokens.darkText))
    }
    return remember(
        settings.lyricOriginalEnabled,
        settings.lyricTranslationEnabled,
        settings.lyricRomaEnabled,
        settings.lyricLineOrder,
        settings.lyricPinyinEnabled,
        settings.lyricFuriganaMode,
        settings.lyricBackingMarkerEnabled,
        settings.lyricDoubleTapToggleEnabled,
        duet,
        secondVoiceColor,
    ) {
        LyricDisplayState(
            lineKinds = resolveLyricLineKinds(settings),
            showPinyin = settings.lyricPinyinEnabled,
            furiganaMode = settings.lyricFuriganaMode,
            backingMarkerEnabled = settings.lyricBackingMarkerEnabled,
            doubleTapToggleEnabled = settings.lyricDoubleTapToggleEnabled,
            duet = duet,
            secondVoiceColor = secondVoiceColor,
        )
    }
}

/** 一行的拼音注音（开关关或无可注汉字为 null）；按行文本缓存，只算可见行 */
@Composable
fun rememberPinyinLine(text: String, enabled: Boolean): String? =
    remember(text, enabled) {
        when {
            enabled -> PinyinAnnotator.annotateLine(text)
            else -> null
        }
    }

/**
 * 一行的振假名（模式关或无可信注音来源为 null，不编造）；
 * 注音位置由调用方按 [LyricFuriganaMode] 决定画在原词上方/下方，
 * 原词正文用 [LyricAnnotations.Furigana.mainText]（已去注音标记）。
 */
@Composable
fun rememberFurigana(
    text: String,
    roma: String?,
    mode: LyricFuriganaMode,
): LyricAnnotations.Furigana? = remember(text, roma, mode) {
    when (mode) {
        LyricFuriganaMode.OFF -> null
        LyricFuriganaMode.ABOVE, LyricFuriganaMode.BELOW ->
            LyricAnnotations.parseFurigana(text, roma)
    }
}

/**
 * 一行的助唱片段（标记关时空表 = 普通渲染，括号原样保留）；
 * 开时片段文本已去括号标记，渲染层异色 + ♪ 标记。
 */
@Composable
fun rememberBackingSegments(
    text: String,
    enabled: Boolean,
): List<LyricAnnotations.Segment> = remember(text, enabled) {
    when {
        enabled -> LyricAnnotations.backingSegments(text)
        else -> emptyList()
    }
}

/** 助唱段在拼接全文中的字符区间；与逐字文本对不齐时返回空表不乱涂 */
fun backingRanges(
    segments: List<LyricAnnotations.Segment>,
    wordsText: String,
): List<IntRange> {
    val joined = segments.joinToString("") { it.text }
    return when {
        joined != wordsText -> emptyList()
        else -> buildList {
            var offset = 0
            segments.forEach { segment ->
                when {
                    segment.isBacking ->
                        add(offset until offset + segment.text.length)
                    else -> Unit
                }
                offset += segment.text.length
            }
        }
    }
}

/**
 * 普通文本的助唱标注：助唱段异色斜体并带 ♪ 标记，
 * 主唱段保持 [baseColor]；无助唱段返回 null 走纯文本原路径。
 */
fun backingAnnotatedText(
    segments: List<LyricAnnotations.Segment>,
    baseColor: Color,
    backingColor: Color,
): AnnotatedString? = segments
    .takeIf { list -> list.any { it.isBacking } }
    ?.let { list ->
        buildAnnotatedString {
            list.forEach { segment ->
                when {
                    segment.isBacking -> {
                        withStyle(
                            SpanStyle(color = backingColor, fontSize = 0.8.em),
                        ) { append(BACKING_MARKER) }
                        withStyle(
                            SpanStyle(
                                color = backingColor.copy(alpha = 0.88f),
                                fontStyle = FontStyle.Italic,
                            ),
                        ) { append(segment.text) }
                    }
                    else -> withStyle(SpanStyle(color = baseColor)) {
                        append(segment.text)
                    }
                }
            }
        }
    }

/**
 * 原词行渲染（两处歌词面共用）：振假名正文、助唱异色+标记、
 * 当前行逐字上色三件事只此一处。注音行本身由调用方按模式
 * 放在本组件上方/下方（见 [LyricFuriganaText]）。
 */
@Composable
fun LyricOriginalText(
    displayText: String,
    furigana: LyricAnnotations.Furigana?,
    backingSegments: List<LyricAnnotations.Segment>,
    isActive: Boolean,
    words: List<LyricWordUi>,
    positionState: State<Long>,
    effects: LyricEffects,
    activeColor: Color,
    dimColor: Color,
    plainColor: Color,
    backingColor: Color,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    fontFamily: FontFamily,
    textAlign: TextAlign,
    fontWeight: FontWeight,
    maxLines: Int = Int.MAX_VALUE,
    modifier: Modifier = Modifier,
) {
    val mainText = furigana?.mainText ?: displayText
    when {
        isActive && words.isNotEmpty() -> {
            // 行高恒定（量高恒占位）：波浪开时逐字 FlowRow 按词块
            // 换行、关时单 Text 按字换行，两者视觉行数可不同，
            // 直接切换会改行高推挤整列。占位高恒 = 同宽同字体的
            // 纯文本实测高（与非当前行 plain Text 同口径），波浪
            // 只改 translationY；FlowRow 偶高一截时溢出绘制进
            // 行距，不改 tops。选量高占位不选恒 FlowRow：默认关
            // 波浪时逐帧只重排一个 Text，恒 FlowRow 要逐帧重排
            // N 个词块 Text，逐帧成本不许新增。首帧未量宽时自然
            // 高，量到后一次修正由锚点残差平移吸收不回跳。
            val density = LocalDensity.current
            val measurer = rememberTextMeasurer()
            var containerWidthPx by remember(words) { mutableIntStateOf(0) }
            val joinedText = remember(words) { words.joinToString("") { it.text } }
            val placeholderHeightPx = remember(
                containerWidthPx, joinedText, fontSize, lineHeight,
                fontFamily, fontWeight, maxLines, measurer,
            ) {
                when {
                    containerWidthPx > 0 -> measurer.measure(
                        text = AnnotatedString(joinedText),
                        style = TextStyle(
                            fontSize = fontSize,
                            lineHeight = lineHeight,
                            fontFamily = fontFamily,
                            fontWeight = fontWeight,
                        ),
                        overflow = TextOverflow.Ellipsis,
                        maxLines = maxLines,
                        constraints = Constraints(maxWidth = containerWidthPx),
                    ).size.height
                    else -> 0
                }
            }
            Box(
                modifier = modifier
                    .fillMaxWidth()
                    .onSizeChanged { containerWidthPx = it.width }
                    .then(
                        when {
                            placeholderHeightPx > 0 -> Modifier.height(
                                with(density) { placeholderHeightPx.toDp() },
                            )
                            else -> Modifier
                        },
                    ),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = when (textAlign) {
                        TextAlign.End -> Arrangement.End
                        TextAlign.Center -> Arrangement.Center
                        else -> Arrangement.Start
                    },
                    verticalAlignment = Alignment.Top,
                ) {
                    // 逐字文本不能插标记字（会错位时间轴），♪ 独立成标在行首
                    backingSegments
                        .takeIf { list -> list.any { it.isBacking } }
                        ?.let {
                            Text(
                                text = BACKING_MARKER.trim(),
                                fontSize = fontSize * 0.8f,
                                lineHeight = lineHeight,
                                fontFamily = fontFamily,
                                color = backingColor,
                            )
                        }
                    WordByWordText(
                        words = words,
                        positionState = positionState,
                        effects = effects,
                        activeColor = activeColor,
                        dimColor = dimColor,
                        fontSize = fontSize,
                        lineHeight = lineHeight,
                        fontFamily = fontFamily,
                        textAlign = textAlign,
                        backingColor = backingColor,
                        backingRanges = backingRanges(
                            backingSegments,
                            words.joinToString("") { it.text },
                        ),
                    )
                }
            }
        }
        else -> Text(
            text = backingAnnotatedText(backingSegments, plainColor, backingColor)
                ?: AnnotatedString(mainText),
            fontSize = fontSize,
            lineHeight = lineHeight,
            fontFamily = fontFamily,
            fontWeight = fontWeight,
            color = plainColor,
            textAlign = textAlign,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
    }
}

/** 振假名注音行：小字弱化，位置（上/下）由调用方排版决定 */
@Composable
fun LyricFuriganaText(
    annotation: String,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    fontFamily: FontFamily,
    color: Color,
    textAlign: TextAlign,
    modifier: Modifier = Modifier,
) {
    Text(
        text = annotation,
        fontSize = fontSize,
        lineHeight = lineHeight,
        fontFamily = fontFamily,
        color = color,
        textAlign = textAlign,
        modifier = modifier,
    )
}

/** 助唱标记：♪ + 空格，与主唱段一眼区分 */
private const val BACKING_MARKER = "♪ "
