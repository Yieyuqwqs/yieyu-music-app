package com.yieyu.core.domain.lyric

import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.LyricWord

/** 平台逐字歌词格式：行头同为 [开始,时长]，差别只在字标签的位置与时间基准。 */
enum class WordLyricFormat {
    /** 网易 YRC：(字开始,字时长,0)字，绝对时间；混有 JSON 署名行 */
    YRC,

    /** QQ QRC 明文：字(字开始,字时长)，绝对时间（接口只回密文，明文解析备给脚本/借字） */
    QRC,

    /** 酷狗 KRC：<相对行首偏移,字时长,0>字 */
    KRC,
}

/** 三格式共用一个手写扫描器（无正则）：先认行头，再按格式切字标签。 */
object WordLyricParser {

    fun parse(raw: String?, format: WordLyricFormat): Lyric {
        val lines = raw.orEmpty().lineSequence()
            .mapNotNull { parseLine(it.trim(), format) }
            .sortedBy { it.timeMs }
            .toList()
        return Lyric(lines)
    }

    private fun parseLine(line: String, format: WordLyricFormat): LyricLine? {
        val header = scanTag(line, 0, '[', ']') ?: return null
        val startMs = header.numbers.getOrNull(0) ?: return null
        val words = scanWords(line, header.end, format, startMs)
        return words.takeIf { it.isNotEmpty() }?.let {
            LyricLine(timeMs = startMs, text = it.joinToString("") { w -> w.text }, words = it)
        }
    }

    /** YRC/KRC 标签在字前，QRC 标签在字后；其余扫描逻辑共用。 */
    private fun scanWords(
        line: String,
        from: Int,
        format: WordLyricFormat,
        lineStartMs: Long,
    ): List<LyricWord> {
        val (open, close) = when (format) {
            WordLyricFormat.YRC, WordLyricFormat.QRC -> '(' to ')'
            WordLyricFormat.KRC -> '<' to '>'
        }
        val words = mutableListOf<LyricWord>()
        var cursor = from
        while (cursor < line.length) {
            val tagAt = line.indexOf(open, cursor).takeIf { it >= 0 } ?: break
            val tag = scanTag(line, tagAt, open, close) ?: break
            val textRange = when (format) {
                WordLyricFormat.QRC -> cursor until tagAt
                else -> tag.end until nextTagAt(line, tag.end, open, close)
            }
            val text = line.substring(textRange)
            val start = tag.numbers.getOrNull(0)
                ?.plus(when (format) { WordLyricFormat.KRC -> lineStartMs; else -> 0L })
            val duration = tag.numbers.getOrNull(1)
            when {
                text.isEmpty() || start == null || duration == null -> Unit
                else -> words += LyricWord(text, start.coerceAtLeast(0L), duration.coerceAtLeast(0L))
            }
            cursor = when (format) {
                WordLyricFormat.QRC -> tag.end
                else -> textRange.last + 1
            }
        }
        return words
    }

    private fun nextTagAt(line: String, from: Int, open: Char, close: Char): Int {
        var at = line.indexOf(open, from)
        while (at >= 0 && scanTag(line, at, open, close) == null) {
            at = line.indexOf(open, at + 1)
        }
        return at.takeIf { it >= 0 } ?: line.length
    }

    private class Tag(val numbers: List<Long>, val end: Int)

    /** 在 [at] 处认 `open 数字,数字,… close`；数字段不全是数字就不是标签（如 [ti:…]）。 */
    private fun scanTag(line: String, at: Int, open: Char, close: Char): Tag? {
        val closeAt = line.indexOf(close, at).takeIf { line.getOrNull(at) == open && it > at }
            ?: return null
        val numbers = line.substring(at + 1, closeAt).split(',')
            .map { it.trim().toLongOrNull() }
        return numbers.takeIf { list -> list.all { it != null } }
            ?.let { Tag(it.filterNotNull(), closeAt + 1) }
    }
}

/** 有逐字时间轴的行占比（0..1）；上层据此决定要不要跨平台借字。 */
fun Lyric.wordCoverage(): Double = when {
    lines.isEmpty() -> 0.0
    else -> lines.count { it.words.isNotEmpty() }.toDouble() / lines.size
}

/**
 * 跨平台同歌借字：本平台只有行级时间时，把 donor 的逐字按文本对齐搬过来。
 * donor 字流先拍平再按归一化文本找连续段，拆行/并行差异（酷狗拆句、网易整句）
 * 都能对上；搬来的字整体平移到本行行首，文本与行时间仍是本平台的。
 */
fun Lyric.withBorrowedWords(donor: Lyric): Lyric {
    val donorWords = donor.lines.flatMap { it.words }
    val donorNorm = donorWords.joinToString("") { normalize(it.text) }
    val wordNormStart = donorWords.runningFold(0) { acc, w -> acc + normalize(w.text).length }
    val consumed = BooleanArray(donorWords.size)
    var cursor = 0

    fun borrowFor(line: LyricLine, nextTimeMs: Long?): List<LyricWord> {
        val target = normalize(line.text).takeIf { it.isNotEmpty() } ?: return emptyList()
        val found = findSegment(donorNorm, wordNormStart, consumed, target, cursor)
            ?: findSegment(donorNorm, wordNormStart, consumed, target, 0)
            ?: return emptyList()
        val segment = donorWords.subList(found.first, found.last + 1)
        val shift = line.timeMs - segment.first().startMs
        val span = segment.last().endMs + shift - line.timeMs
        val fits = nextTimeMs == null || span <= (nextTimeMs - line.timeMs) + BORROW_SLACK_MS
        return when {
            fits -> segment.map { it.copy(startMs = it.startMs + shift) }
                .also { for (i in found) consumed[i] = true; cursor = found.last + 1 }
            else -> emptyList()
        }
    }

    return copy(
        lines = lines.mapIndexed { index, line ->
            when {
                line.words.isNotEmpty() -> line
                else -> line.copy(words = borrowFor(line, lines.getOrNull(index + 1)?.timeMs))
            }
        },
    )
}

/** 在 donor 归一化字流里找与 [target] 全等、且起止都落在字边界上的未消费连续段。 */
private fun findSegment(
    donorNorm: String,
    wordNormStart: List<Int>,
    consumed: BooleanArray,
    target: String,
    fromWord: Int,
): IntRange? {
    val boundaries = wordNormStart.toSet()
    var at = donorNorm.indexOf(target, wordNormStart.getOrElse(fromWord) { donorNorm.length })
    while (at >= 0) {
        val end = at + target.length
        val first = wordNormStart.indexOf(at)
        val last = wordNormStart.indexOf(end) - 1
        val usable = at in boundaries && end in boundaries && first >= 0 && last >= first &&
            (first..last).none { consumed[it] }
        usable.takeIf { it }?.let { return first..last }
        at = donorNorm.indexOf(target, at + 1)
    }
    return null
}

/** 归一化只留字母数字：空格/标点差异不挡借字，繁简差异不硬凑（对不上就不借）。 */
private fun normalize(text: String): String =
    text.filter { it.isLetterOrDigit() }.lowercase()

/**
 * 行内插值兜底：没有逐字的行按字重把行时长摊开（汉字逐字、英文整词），
 * 拼回的文本与原行逐字相等；已有逐字的行原样保留。
 */
fun Lyric.withInterpolatedWords(): Lyric = copy(
    lines = lines.mapIndexed { index, line ->
        when {
            line.words.isNotEmpty() || line.text.isBlank() -> line
            else -> line.copy(words = interpolate(line, lines.getOrNull(index + 1)?.timeMs))
        }
    },
)

private fun interpolate(line: LyricLine, nextTimeMs: Long?): List<LyricWord> {
    val units = splitUnits(line.text)
    val totalWeight = units.sumOf { it.second }.coerceAtLeast(1)
    val span = (nextTimeMs?.minus(line.timeMs) ?: totalWeight * MS_PER_WEIGHT)
        .coerceIn(MIN_LINE_SPAN_MS, MAX_LINE_SPAN_MS)
    var weightBefore = 0
    return units.map { (text, weight) ->
        val start = line.timeMs + span * weightBefore / totalWeight
        weightBefore += weight
        val end = line.timeMs + span * weightBefore / totalWeight
        LyricWord(text, start, (end - start).coerceAtLeast(1L))
    }
}

/** 切字单位：汉字/假名/谚文逐字，字母数字连成词，空格标点贴前一单位（保拼接相等）。 */
private fun splitUnits(text: String): List<Pair<String, Int>> {
    val units = mutableListOf<StringBuilder>()
    for (ch in text) {
        val joinsPrevious = when {
            ch.isWhitespace() || !ch.isLetterOrDigit() -> units.isNotEmpty()
            ch.code >= CJK_START -> false
            else -> units.lastOrNull()?.lastOrNull()
                ?.let { it.isLetterOrDigit() && it.code < CJK_START } == true
        }
        when {
            joinsPrevious -> units.last().append(ch)
            else -> units += StringBuilder().append(ch)
        }
    }
    return units.map { unit ->
        val weight = unit.count { it.isLetterOrDigit() }
            .let { when { unit.first().code >= CJK_START -> it * 2; else -> it } }
            .coerceAtLeast(1)
        unit.toString() to weight
    }
}

private const val BORROW_SLACK_MS = 1_500L
private const val MIN_LINE_SPAN_MS = 800L
private const val MAX_LINE_SPAN_MS = 15_000L
private const val MS_PER_WEIGHT = 220L
private const val CJK_START = 0x2E80
