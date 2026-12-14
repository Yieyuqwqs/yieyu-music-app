package com.yieyu.core.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import com.yieyu.core.domain.lyric.lyricGraphemes

/**
 * 逐字扫光羽化（借鉴坤音 / music-lyric-player 的 mask 羽化法，
 * 只借方法不抄代码）。
 *
 * 旧实现逐 UTF-16 字符上色：代理对、组合符、ZWJ emoji 会被
 * 切碎，且已唱/未唱边界是整字硬切色，字号越大跳变越明显。
 *
 * 字形簇切分与边界渐变纯数学在 domain（LyricFeatherMath，
 * 四面共用）；本文件只管量宽累加（[measureLyricWords]）：
 * 每字形实测宽累加定位，结果由调用方 remember 缓存，
 * 逐帧只换色不重测。颜色仍是用户选的已唱/未唱色，无框无盒。
 */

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
