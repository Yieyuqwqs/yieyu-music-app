package com.yieyu.core.domain.lyric

import java.text.BreakIterator

/**
 * 逐字扫光羽化纯数学（借鉴坤音 / music-lyric-player 的 mask
 * 羽化法，只借方法不抄代码）：沉浸/歌词窗/迷你条/桌面歌词
 * 四面共用同一口径，桌面歌词此前逐 UTF-16 切 span 会把代理对
 * 切碎且无羽化，现与三面同走字形簇 + 覆盖率渐变。
 *
 * 三步：字形簇切分（[lyricGraphemes]，ZWJ/肤色/变体/国旗不切碎）、
 * 边界渐变窗口（[lyricFeatherFactor]，半宽默认字号/14，
 * 首字形放宽 1.5 倍、尾字形收窄 0.5 倍）、smoothstep 覆盖率。
 * 量宽累加在 core/ui（LyricFeather），颜色仍是用户选色无框。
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

/** 羽化半宽基准：字号/14 ≈ 0.071em（坤音 feather 半宽口径） */
private const val FEATHER_HALF_WIDTH_DIVISOR = 14f
private const val FEATHER_FIRST_FACTOR = 1.5f
private const val FEATHER_LAST_FACTOR = 0.5f
