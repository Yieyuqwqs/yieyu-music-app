package com.yieyu.core.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import java.text.BreakIterator

/**
 * 逐字扫光羽化（借鉴坤音 / music-lyric-player 的 mask 羽化法，
 * 只借方法不抄代码）。
 *
 * 旧实现逐 UTF-16 字符上色：代理对、组合符、ZWJ emoji 会被
 * 切碎，且已唱/未唱边界是整字硬切色，字号越大跳变越明显。
 *
 * 羽化法三步：
 * 1. 字形簇切分（[lyricGraphemes]）：BreakIterator 切分后
 *    再合并 ZWJ 链/肤色/变体选择符/国旗对，任何字形不切碎；
 * 2. 量宽累加（[measureLyricWords]）：每字形实测宽累加定位，
 *    结果由调用方 remember 缓存，逐帧只换色不重测；
 * 3. 边界渐变窗口（[lyricFeatherFactor]）：已唱边界按词进度
 *    在词宽上移动，字形点亮比例 = 边界对字形跨度的覆盖率，
 *    边界前后各扩一个羽化半宽（默认字号/14 ≈ 0.071em，
 *    首字形放宽 1.5 倍、尾字形收窄 0.5 倍）smoothstep 渐变，
 *    相邻字形在边界到达前微微预亮，扫光连续流动不硬切。
 * 颜色仍是用户选的已唱/未唱色，无框无盒。
 */

/** 一个字形簇：[text] 为完整簇，[startOffset] 为全文字符下标 */
data class LyricGrapheme(val text: String, val startOffset: Int)

/** 字形簇切分：emoji/组合字符/国旗/肤色修饰永不切碎 */
fun lyricGraphemes(text: String): List<LyricGrapheme> {
    val iterator = BreakIterator.getCharacterInstance()
    iterator.setText(text)
    val clusters = mutableListOf<LyricGrapheme>()
    var start = iterator.first()
    var end = iterator.next()
    while (end != BreakIterator.DONE) {
        val cluster = text.substring(start, end)
        val previous = clusters.lastOrNull()
        when {
            previous != null && joinsPrevious(cluster, previous.text) ->
                clusters[clusters.lastIndex] = previous.copy(
                    text = previous.text + cluster,
                )
            else -> clusters += LyricGrapheme(cluster, start)
        }
        start = end
        end = iterator.next()
    }
    return clusters
}

/**
 * 后簇是否应并入前簇：BreakIterator 在部分平台会把 ZWJ 链、
 * 肤色、变体选择符、国旗对切开，这里按码点类别合并兜底，
 * 口径与 scripts/test_logic.py 的 lyric_graphemes 镜像一致。
 */
private fun joinsPrevious(cluster: String, previous: String): Boolean {
    val first = cluster.codePointAt(0)
    val type = Character.getType(first)
    return when {
        previous.endsWith(ZWJ) -> true
        first == ZWJ_CODE_POINT -> true
        type == Character.NON_SPACING_MARK.toInt() -> true
        type == Character.COMBINING_SPACING_MARK.toInt() -> true
        type == Character.ENCLOSING_MARK.toInt() -> true
        first in VARIATION_SELECTOR_RANGE -> true
        first in SKIN_TONE_RANGE -> true
        first == KEYCAP_CODE_POINT -> true
        isRegionalIndicator(first) &&
            previous.codePointCount(0, previous.length) == 1 &&
            isRegionalIndicator(previous.codePointAt(0)) -> true
        else -> false
    }
}

private fun isRegionalIndicator(codePoint: Int): Boolean =
    codePoint in REGIONAL_INDICATOR_RANGE

private const val ZWJ = "\u200D"
private const val ZWJ_CODE_POINT = 0x200D
private const val KEYCAP_CODE_POINT = 0x20E3
private val VARIATION_SELECTOR_RANGE = 0xFE00..0xFE0F
private val SKIN_TONE_RANGE = 0x1F3FB..0x1F3FF
private val REGIONAL_INDICATOR_RANGE = 0x1F1E6..0x1F1FF

/** 首字形羽化放宽、尾字形收窄（单字形词不放宽不收窄） */
fun lyricFeatherEdgeFactor(indexInWord: Int, graphemeCount: Int): Float = when {
    graphemeCount <= 1 -> 1f
    indexInWord <= 0 -> FEATHER_FIRST_FACTOR
    indexInWord >= graphemeCount - 1 -> FEATHER_LAST_FACTOR
    else -> 1f
}

/**
 * 羽化半宽（px）：基准档（用户羽化宽度 50%）为字号/14
 * ≈ 0.071em；宽度百分比按比例缩放，0% 即硬边（半宽 0）。
 */
fun lyricFeatherHalfWidthPx(
    fontSizePx: Float,
    featherFraction: Float,
    indexInWord: Int,
    graphemeCount: Int,
): Float = fontSizePx / FEATHER_HALF_WIDTH_DIVISOR *
    (featherFraction.coerceIn(0f, 1f) * 2f) *
    lyricFeatherEdgeFactor(indexInWord, graphemeCount)

/**
 * 字形点亮比例 0..1：已唱边界 [boundaryPx] 对字形跨度
 * [[startPx], [startPx]+[widthPx]] 的覆盖率，边界前后各扩
 * [halfWidthPx] 羽化，覆盖比例 smoothstep 渐变。
 * 边界未到字形前半宽恒 0（不预亮远字）、越过后半宽恒 1
 * （唱完不差一口气）；单字形词唱到中点恰半亮。
 */
fun lyricFeatherFactor(
    startPx: Float,
    widthPx: Float,
    boundaryPx: Float,
    halfWidthPx: Float,
): Float {
    val half = halfWidthPx.coerceAtLeast(0f)
    val span = widthPx.coerceAtLeast(0f) + half * 2f
    val t = when {
        span <= 0f -> when {
            boundaryPx >= startPx -> 1f
            else -> 0f
        }
        else -> ((boundaryPx - startPx + half) / span).coerceIn(0f, 1f)
    }
    return t * t * (3f - 2f * t)
}

/** 一个字形的量宽定位（词内坐标，px） */
data class LyricGraphemeLayout(
    val text: String,
    /** 全文字符下标（助唱范围判定用） */
    val globalStartOffset: Int,
    /** 词内起始 x（累加量宽） */
    val startPx: Float,
    val widthPx: Float,
    val indexInWord: Int,
    val graphemeCount: Int,
)

/** 一个词块的量宽布局：字形定位 + 词总宽 */
data class LyricWordLayout(
    val word: LyricWordUi,
    /** 词在整行词表中的下标（推下一词起始用，重复词不串位） */
    val wordIndex: Int,
    val graphemes: List<LyricGraphemeLayout>,
    val widthPx: Float,
)

/**
 * 量宽累加：逐字形测前缀宽取差（保留整形/连字的影响，
 * 不逐字形孤立量宽），字形起始 = 前缀宽累加。
 * 调用方 remember 缓存本结果（键 = 词表/字号/字体），
 * 播放逐帧只按进度换色，绝不每帧重测整行。
 */
fun measureLyricWords(
    words: List<LyricWordUi>,
    measurer: TextMeasurer,
    style: TextStyle,
): List<LyricWordLayout> {
    var globalOffset = 0
    return words.mapIndexed { wordIndex, word ->
        val graphemes = lyricGraphemes(word.text)
        var prefixPx = 0f
        val layouts = graphemes.mapIndexed { index, grapheme ->
            val measuredPx = measurer.measure(
                text = AnnotatedString(
                    word.text.substring(0, grapheme.startOffset + grapheme.text.length),
                ),
                style = style,
                overflow = TextOverflow.Clip,
                softWrap = false,
                maxLines = 1,
            ).size.width.toFloat()
            val layout = LyricGraphemeLayout(
                text = grapheme.text,
                globalStartOffset = globalOffset + grapheme.startOffset,
                startPx = prefixPx,
                widthPx = (measuredPx - prefixPx).coerceAtLeast(0f),
                indexInWord = index,
                graphemeCount = graphemes.size,
            )
            prefixPx = measuredPx
            layout
        }
        globalOffset += word.text.length
        LyricWordLayout(
            word = word,
            wordIndex = wordIndex,
            graphemes = layouts,
            widthPx = prefixPx,
        )
    }
}

/**
 * 等宽兜底布局（无量宽器时用，如迷你播放器逐字高亮）：
 * 每字形宽 1 单位、字号按 1 单位计，羽化口径与量宽版一致，
 * 只是边界按字形个数推进而非像素。
 */
fun equalWidthLyricWords(words: List<LyricWordUi>): List<LyricWordLayout> {
    var globalOffset = 0
    return words.mapIndexed { wordIndex, word ->
        val graphemes = lyricGraphemes(word.text)
        val layouts = graphemes.mapIndexed { index, grapheme ->
            LyricGraphemeLayout(
                text = grapheme.text,
                globalStartOffset = globalOffset + grapheme.startOffset,
                startPx = index.toFloat(),
                widthPx = 1f,
                indexInWord = index,
                graphemeCount = graphemes.size,
            )
        }
        globalOffset += word.text.length
        LyricWordLayout(
            word = word,
            wordIndex = wordIndex,
            graphemes = layouts,
            widthPx = graphemes.size.toFloat(),
        )
    }
}

/** 羽化半宽基准：字号/14 ≈ 0.071em（坤音 feather 半宽口径） */
private const val FEATHER_HALF_WIDTH_DIVISOR = 14f
private const val FEATHER_FIRST_FACTOR = 1.5f
private const val FEATHER_LAST_FACTOR = 0.5f
