package com.yieyu.core.domain.util

/** 歌词注音与助唱标记的识别（纯函数，可单测）。原则是「只认数据里真实存在的标记，识别不出就不编造」：
 * 振假名只来自内嵌标记或假名形式的音译行；助唱段只认明确的括号标记形态，普通括号（备注/出处/舞台提示）谨慎不误判。 */
object LyricAnnotations {

    /** 一行歌词的振假名拆分：[mainText] 为去标记后的原词，[annotation] 为假名注音 */
    data class Furigana(val mainText: String, val annotation: String)

    /** 歌词片段：[isBacking] 为 true 表示助唱/合唱段（文本已去括号标记） */
    data class Segment(val text: String, val isBacking: Boolean)

    /** 解析振假名，无可信注音来源时返回 null（不编造）。 */
    fun parseFurigana(text: String, roma: String? = null): Furigana? =
        text.trim().takeIf { it.isNotEmpty() }?.let { trimmed ->
            inlineFurigana(trimmed) ?: romaFurigana(trimmed, roma)
        }

    /** 把一行歌词切成主唱/助唱片段（相邻同类合并、空段丢弃）。 */
    fun backingSegments(text: String): List<Segment> {
        val brackets = bracketSpans(text)
        val outside = buildString {
            var cursor = 0
            for (span in brackets) {
                append(text, cursor, span.first)
                cursor = span.last + 1
            }
            append(text, cursor, text.length)
        }
        val raw = mutableListOf<Segment>()
        var cursor = 0
        for (span in brackets) {
            raw += Segment(text.substring(cursor, span.first), false)
            val content = text.substring(span.first + 1, span.last)
            val backing = isBacking(kindOf(text[span.first]), content, outside)
            raw += Segment(
                when (backing) {
                    true -> content.trim()
                    false -> text.substring(span.first, span.last + 1)
                },
                backing,
            )
            cursor = span.last + 1
        }
        raw += Segment(text.substring(cursor), false)
        return raw.filter { it.text.isNotEmpty() }
            .fold(emptyList<Segment>()) { acc, segment ->
                acc.lastOrNull()
                    ?.takeIf { it.isBacking == segment.isBacking }
                    ?.let { last ->
                        acc.dropLast(1) +
                            Segment(last.text + segment.text, segment.isBacking)
                    }
                    ?: acc + segment
            }
    }

    /** 一行歌词是否含助唱/合唱段，口径与 [backingSegments] 一致 */
    fun hasBacking(text: String): Boolean =
        backingSegments(text).any { it.isBacking }

    // 振假名

    private fun inlineFurigana(text: String): Furigana? {
        val braces = braceFuriganaSpans(text)
        val parens = parenKanaSpans(text)
        return when {
            braces.isNotEmpty() -> furiganaOrNull(
                main = replaceSpans(text, braces) { it.second.first.trim() },
                annotation = braces.joinToString("") { it.second.second.trim() },
            )
            parens.isNotEmpty() -> furiganaOrNull(
                main = replaceSpans(text, parens) { "" },
                annotation = parens.joinToString("") {
                    it.second.filterNot(Char::isWhitespace)
                },
            )
            else -> null
        }
    }

    /** 把 [spans]（范围 to 替换文本）逐段替换进 [text]，段外原样 */
    private fun <T> replaceSpans(
        text: String,
        spans: List<Pair<IntRange, T>>,
        replacement: (Pair<IntRange, T>) -> String,
    ): String = buildString {
        var cursor = 0
        for (span in spans) {
            append(text, cursor, span.first.first)
            append(replacement(span))
            cursor = span.first.last + 1
        }
        append(text, cursor, text.length)
    }

    private fun romaFurigana(text: String, roma: String?): Furigana? =
        roma?.trim()
            ?.takeIf { it.isNotEmpty() && it.all(::isKanaClass) }
            ?.takeIf { text.any(::isKanji) }
            ?.let { furiganaOrNull(main = text, annotation = it) }

    /** 主词/注音任一为空、或注音与主词相同（无注音意义）时不成立 */
    private fun furiganaOrNull(main: String, annotation: String): Furigana? {
        val cleanMain = TextScan.collapseSpaces(main).trim()
        val cleanAnnotation = annotation.trim()
        return Furigana(cleanMain, cleanAnnotation).takeIf {
            cleanMain.isNotEmpty() &&
                cleanAnnotation.isNotEmpty() &&
                cleanMain != cleanAnnotation
        }
    }

    private fun isKanji(char: Char): Boolean = char in '一'..'鿿'

    // 助唱判定策略表

    private enum class BracketKind { ANGLE, SQUARE, PAREN }

    private fun kindOf(open: Char): BracketKind = when (open) {
        '【' -> BracketKind.ANGLE
        '[' -> BracketKind.SQUARE
        else -> BracketKind.PAREN
    }

    private fun isBacking(
        kind: BracketKind,
        content: String,
        outsideText: String,
    ): Boolean = when (kind) {
        BracketKind.ANGLE -> content.trim().lowercase() !in SECTION_LABELS
        BracketKind.SQUARE -> isSquareBacking(content)
        BracketKind.PAREN -> isParenBacking(content, outsideText)
    }

    private fun isSquareBacking(content: String): Boolean = when {
        content.trim().lowercase() in SECTION_LABELS -> false
        hasBackingKeyword(content) -> true
        // [00:12.34] 时间戳、[Verse 1] 编号段落：带数字的不是歌词段
        content.any(Char::isDigit) -> false
        else -> content.any { isKanji(it) || isKana(it) }
    }

    private fun isParenBacking(content: String, outsideText: String): Boolean = when {
        content.trim().lowercase() in SECTION_LABELS -> false
        hasBackingKeyword(content) -> true
        isEcho(content, outsideText) -> true
        else -> isVocalization(content)
    }

    private fun hasBackingKeyword(content: String): Boolean =
        BACKING_KEYWORDS.any { it in content.lowercase() }

    /** 回声复唱：括号内是括号外主唱词的复述（至少两字，单字太易误判） */
    private fun isEcho(content: String, outsideText: String): Boolean =
        normalizeForEcho(content)
            .takeIf { it.length >= 2 }
            ?.let { it in normalizeForEcho(outsideText) }
            ?: false

    private fun normalizeForEcho(text: String): String =
        text.filterNot { it.isWhitespace() || it in ECHO_PUNCTUATION }

    /** 纯语气词哼唱：（啦啦啦）/（啊）/(yeah) 这类无实词的助唱垫音 */
    private fun isVocalization(content: String): Boolean {
        val stripped = normalizeForEcho(content)
        return stripped.isNotEmpty() && when {
            stripped.lowercase() in LATIN_VOCALIZATIONS -> true
            else -> stripped.all { it in VOCAL_CHARS }
        }
    }

    private fun isKana(char: Char): Boolean =
        char in 'ぁ'..'ヶ' || char in 'ｦ'..'ﾟ'

    /** {主词|注音} 各段：范围 to (主词 to 注音)，两段都不含 {}| 且非空 */
    private fun braceFuriganaSpans(
        text: String,
    ): List<Pair<IntRange, Pair<String, String>>> =
        TextScan.collect(text) { index ->
            val bar = TextScan.runEnd(text, index + 1) { it !in "{}|" }
            val close = TextScan.runEnd(text, bar + 1) { it !in "{}|" }
            val valid = text[index] == '{' && bar > index + 1 &&
                bar < text.length && text[bar] == '|' &&
                close > bar + 1 && close < text.length && text[close] == '}'
            (close + 1 to ((index..close) to
                (text.substring(index + 1, bar) to
                    text.substring(
                        minOf(bar + 1, text.length),
                        minOf(close, text.length),
                    )))).takeIf { valid }
        }.map { it.second }

    /** （假名）/(假名) 各段：范围 to 假名段（假名与空白，至少一字） */
    private fun parenKanaSpans(text: String): List<Pair<IntRange, String>> =
        TextScan.collect(text) { index ->
            val close = TextScan.runEnd(text, index + 1) { isKanaClass(it) }
            val valid = text[index] in "（(" && close > index + 1 &&
                close < text.length && text[close] in "）)"
            (close + 1 to ((index..close) to
                text.substring(index + 1, close))).takeIf { valid }
        }.map { it.second }

    /** 假名字符类：ぁ-ん ァ-ヶ ｦ-ﾟ ー ・ 与 Java 空白 */
    private fun isKanaClass(char: Char): Boolean =
        char in 'ぁ'..'ん' || char in 'ァ'..'ヶ' || char in 'ｦ'..'ﾟ' ||
            char == 'ー' || char == '・' || TextScan.isSpace(char)

    /**
     * 助唱括号段范围：【】/[]/（）/() 四种，内文至少一字且不含同对括号。
     * 内文里再出现开括号则外层不成立、内层另行匹配（与原交替扫描同口径）。
     */
    private fun bracketSpans(text: String): List<IntRange> {
        val pairs = mapOf('【' to '】', '[' to ']', '（' to '）', '(' to ')')
        return TextScan.collect(text) { index ->
            val closeChar = pairs[text[index]]
            val close = TextScan.runEnd(text, index + 1) {
                it != text[index] && it != closeChar
            }
            val valid = closeChar != null && close > index + 1 &&
                close < text.length && text[close] == closeChar
            (close + 1 to (index..close)).takeIf { valid }
        }.map { it.second }
    }

    private val BACKING_KEYWORDS = listOf(
        "助唱", "合唱", "和声", "伴唱", "齐唱", "backing", "harmony", "chorus",
    )

    /** 段落结构标签（小写比对）：是结构标记不是助唱词；合唱/助唱不在此列 */
    private val SECTION_LABELS = setOf(
        "主歌", "副歌", "前奏", "间奏", "尾奏", "桥段", "引子",
        "verse", "pre-chorus", "bridge", "intro", "outro", "chorus",
    )

    private const val ECHO_PUNCTUATION = "，。！？、,.!?~～…·：:；;"

    private const val VOCAL_CHARS = "啦啊哦喔嗯哎唉嘿嗨哟呦耶唔哼呵哈嘻呐咿呀哇"

    private val LATIN_VOCALIZATIONS = setOf(
        "oh", "ooh", "ah", "eh", "yeah", "la", "na", "hey", "woo", "hmm",
    )
}
