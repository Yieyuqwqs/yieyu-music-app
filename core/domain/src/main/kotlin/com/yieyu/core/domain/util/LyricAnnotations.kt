package com.yieyu.core.domain.util

/**
 * 歌词注音与助唱标记的识别（纯函数，可单测）。
 *
 * 原则是「只认数据里真实存在的标记，识别不出就不编造」：
 * 振假名只来自内嵌标记或假名形式的音译行；助唱段只认明确的
 * 括号标记形态，普通括号（备注/出处/舞台提示）谨慎不误判。
 * 渲染层据此决定注音位置与助唱弱化样式，识别口径只此一处。
 */
object LyricAnnotations {

    /** 一行歌词的振假名拆分：[mainText] 为去标记后的原词，[annotation] 为假名注音 */
    data class Furigana(val mainText: String, val annotation: String)

    /** 歌词片段：[isBacking] 为 true 表示助唱/合唱段（文本已去括号标记） */
    data class Segment(val text: String, val isBacking: Boolean)

    /**
     * 解析振假名，无可信注音来源时返回 null（不编造）。
     *
     * 识别顺序（策略表，先命中先用）：
     * 1. 内嵌花括号标记 `{漢字|かんじ}`：标记显式，注音不限假名；
     * 2. 汉字后括号假名 `漢字(かんじ)` / `漢字（かんじ）`：
     *    括号内须全假名，普通括号备注不剥；
     * 3. [roma] 音译行本身是假名（如假名注音行）且原词含汉字：
     *    整行作注音。拉丁字母罗马音不是振假名，不冒充。
     */
    fun parseFurigana(text: String, roma: String? = null): Furigana? =
        text.trim().takeIf { it.isNotEmpty() }?.let { trimmed ->
            inlineFurigana(trimmed) ?: romaFurigana(trimmed, roma)
        }

    /**
     * 把一行歌词切成主唱/助唱片段（相邻同类合并、空段丢弃）。
     *
     * 助唱判定按括号形态分策略，普通括号谨慎不误判：
     * - `【…】`：显式标记，段落标签（【副歌】等）除外；
     * - `[…]`：含助唱关键词、或纯中日文歌词片段；时间戳/英文段落标签不算；
     * - `(…)` / `（…）`：含助唱关键词、复唱主唱词（回声）、
     *   或纯语气词哼唱；其余（备注/出处/舞台提示）按普通文本保留原样。
     */
    fun backingSegments(text: String): List<Segment> {
        val outside = BRACKET_REGEX.replace(text, "")
        val raw = mutableListOf<Segment>()
        var cursor = 0
        for (match in BRACKET_REGEX.findAll(text)) {
            raw += Segment(text.substring(cursor, match.range.first), false)
            val content = match.groupValues.drop(1).first { it.isNotEmpty() }
            val backing = isBacking(kindOf(match.value.first()), content, outside)
            raw += Segment(
                when (backing) {
                    true -> content.trim()
                    false -> match.value
                },
                backing,
            )
            cursor = match.range.last + 1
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

    // ------------------------------------------------------------------
    // 振假名
    // ------------------------------------------------------------------

    private fun inlineFurigana(text: String): Furigana? = when {
        BRACE_FURIGANA_REGEX.containsMatchIn(text) -> furiganaOrNull(
            main = BRACE_FURIGANA_REGEX.replace(text) {
                it.groupValues[1].trim()
            },
            annotation = BRACE_FURIGANA_REGEX.findAll(text)
                .joinToString("") { it.groupValues[2].trim() },
        )
        PAREN_KANA_REGEX.containsMatchIn(text) -> furiganaOrNull(
            main = PAREN_KANA_REGEX.replace(text, ""),
            annotation = PAREN_KANA_REGEX.findAll(text)
                .joinToString("") { it.groupValues[1].filterNot(Char::isWhitespace) },
        )
        else -> null
    }

    private fun romaFurigana(text: String, roma: String?): Furigana? =
        roma?.trim()
            ?.takeIf { KANA_ONLY_REGEX.matches(it) }
            ?.takeIf { text.any(::isKanji) }
            ?.let { furiganaOrNull(main = text, annotation = it) }

    /** 主词/注音任一为空、或注音与主词相同（无注音意义）时不成立 */
    private fun furiganaOrNull(main: String, annotation: String): Furigana? {
        val cleanMain = main.replace(WHITESPACE_REGEX, " ").trim()
        val cleanAnnotation = annotation.trim()
        return Furigana(cleanMain, cleanAnnotation).takeIf {
            cleanMain.isNotEmpty() &&
                cleanAnnotation.isNotEmpty() &&
                cleanMain != cleanAnnotation
        }
    }

    private fun isKanji(char: Char): Boolean = char in '一'..'鿿'

    // ------------------------------------------------------------------
    // 助唱判定策略表
    // ------------------------------------------------------------------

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

    private val BRACE_FURIGANA_REGEX = Regex("""\{([^{}|]+)\|([^{}|]+)\}""")
    private val PAREN_KANA_REGEX =
        Regex("""[（(]([ぁ-んァ-ヶｦ-ﾟー・\s]+)[）)]""")
    private val KANA_ONLY_REGEX =
        Regex("""[ぁ-んァ-ヶｦ-ﾟー・\s]+""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val BRACKET_REGEX = Regex(
        """【([^【】]+)】|\[([^\[\]]+)\]|（([^（）]+)）|\(([^()]+)\)""",
    )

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
