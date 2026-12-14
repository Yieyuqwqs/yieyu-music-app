package com.yieyu.core.domain.util

/**
 * 手写文本扫描收口（2026-12-14 夜雨拍板：全仓不用正则）。
 *
 * 这里只放多处共用的扫描原语，字符类口径与原正则逐字对齐：
 * 空白 = Java `\s` 的六个 ASCII 字符（不是 Unicode 空白）、
 * 数字/词字符 = ASCII、大小写不敏感 = ASCII 折叠（原 `(?i)` 无
 * UNICODE_CASE 标志）、行终止符 = Java `.` 排除的那五个。
 * 各文件特有的形态（脱敏七遍、歌词括号、XML 标签…）在本地扫描，
 * 只借这里的原语，不把形态塞进收口层。
 */
object TextScan {

    /** Java `\s`：[ \t\n\x0B\f\r] */
    fun isSpace(char: Char): Boolean =
        char == ' ' || char == '\t' || char == '\n' ||
            char == '\u000B' || char == '\u000C' || char == '\r'

    /** Java `\d`：ASCII 数字 */
    fun isDigit(char: Char): Boolean = char in '0'..'9'

    /** ASCII 字母数字 */
    fun isAlnum(char: Char): Boolean =
        char in 'a'..'z' || char in 'A'..'Z' || isDigit(char)

    /** Java `\w`：ASCII 字母数字下划线 */
    fun isWord(char: Char): Boolean =
        char in 'a'..'z' || char in 'A'..'Z' || isDigit(char) || char == '_'

    /**
     * Java `\b` 词边界：注意词字符在这里是 Unicode letter/digit（与 ASCII 的
     * `\w` 不同），汉字与拉丁字母相邻不算边界（「卡密Bearer」无边界）。
     */
    fun isBoundary(text: String, index: Int): Boolean {
        val before = index > 0 && isBoundaryWord(Character.codePointBefore(text, index))
        val after = index < text.length &&
            isBoundaryWord(Character.codePointAt(text, index))
        return before != after
    }

    private fun isBoundaryWord(codePoint: Int): Boolean =
        Character.isLetterOrDigit(codePoint) || codePoint == '_'.code

    /** Java `.` 不匹配的行终止符 */
    fun isLineTerminator(char: Char): Boolean =
        char == '\n' || char == '\r' || char == '\u0085' ||
            char == '\u2028' || char == '\u2029'

    /** 从 [start] 起连续满足 [predicate] 的一段的结束下标（不含） */
    fun runEnd(text: String, start: Int, predicate: (Char) -> Boolean): Int {
        var index = start
        while (index < text.length && predicate(text[index])) index++
        return index
    }

    /** 跳过一段 Java `\s` 空白，返回其后下标 */
    fun skipSpaces(text: String, start: Int): Int = runEnd(text, start, ::isSpace)

    /** ASCII 大小写折叠后的字符相等（原 `(?i)` 口径） */
    fun asciiEqualsIgnoreCase(a: Char, b: Char): Boolean =
        a == b || (a in 'a'..'z' && a - 32 == b) || (a in 'A'..'Z' && a + 32 == b)

    /** [text] 在 [start] 处是否以 [needle] 开头（ASCII 大小写不敏感） */
    fun startsWithIgnoreCase(text: String, start: Int, needle: String): Boolean =
        start >= 0 && start + needle.length <= text.length &&
            needle.indices.all { asciiEqualsIgnoreCase(text[start + it], needle[it]) }

    /** 从 [from] 起找 [needle] 的 ASCII 大小写不敏感首次出现，无则 -1 */
    fun indexOfIgnoreCase(text: String, needle: String, from: Int = 0): Int {
        var index = maxOf(from, 0)
        while (index + needle.length <= text.length) {
            if (startsWithIgnoreCase(text, index, needle)) return index
            index++
        }
        return -1
    }

    /** 连续空白段压成单个空格（原 `\s+` → " "）；[extra] 追加的字符同样算空白段成员 */
    fun collapseSpaces(text: String, extra: (Char) -> Boolean = { false }): String =
        splice(text) { index ->
            val end = runEnd(text, index) { isSpace(it) || extra(it) }
            (end to " ").takeIf { end > index }
        }

    /**
     * 左到右扫描替换骨架（原 findAll + replace 的走法）：[matchAt] 在每个下标
     * 试匹配，命中返回 (匹配结束下标, 替换文本)，未命中返回 null 前进一格；
     * 命中段之间原文保留，命中后从其结束处继续（不重叠）。
     */
    fun splice(text: String, matchAt: (Int) -> Pair<Int, String>?): String {
        val out = StringBuilder(text.length)
        var cursor = 0
        var index = 0
        while (index < text.length) {
            val match = matchAt(index)
            index = match?.let { (end, replacement) ->
                out.append(text, cursor, index).append(replacement)
                cursor = end
                end
            } ?: index + 1
        }
        return out.append(text, cursor, text.length).toString()
    }

    /** [splice] 的收集版：逐段命中收集 (起始下标, 载荷)，未命中前进一格 */
    fun <T> collect(
        text: String,
        matchAt: (Int) -> Pair<Int, T>?,
    ): List<Pair<Int, T>> {
        val found = mutableListOf<Pair<Int, T>>()
        var index = 0
        while (index < text.length) {
            val match = matchAt(index)
            index = match?.let { (end, payload) ->
                found += index to payload
                end
            } ?: index + 1
        }
        return found
    }

    /** 字面串 [marker] 的全部出现下标序列（逐处试、失败试下一处的骨架） */
    fun occurrences(text: String, marker: String): Sequence<Int> =
        generateSequence(text.indexOf(marker)) { previous ->
            text.indexOf(marker, previous + 1)
        }.takeWhile { it >= 0 }

    /** 整串形态校验：长度在 [minLength]..[maxLength] 且每字满足 [predicate] */
    fun allMatch(
        text: String,
        minLength: Int,
        maxLength: Int,
        predicate: (Char) -> Boolean,
    ): Boolean = text.length in minLength..maxLength && text.all(predicate)

    /**
     * 标记后紧跟的数字串（原 `标记(\d+)` 的 find）：逐个标记出现位置试，
     * 标记后不是数字就试下一处，全无返回 null。
     */
    fun digitsAfter(text: String, marker: String): String? =
        occurrences(text, marker).firstNotNullOfOrNull { at ->
            val start = at + marker.length
            val end = runEnd(text, start, ::isDigit)
            text.substring(start, end).takeIf { end > start }
        }

    /**
     * query 参数值（原 `[?&]name=([^&]+)` / `[?&]name=(\d+)` 的 find）：
     * 参数名前必须是 ? 或 &，值取满足 [valueChar] 的连续段，逐处试。
     */
    fun queryParamValue(
        text: String,
        name: String,
        valueChar: (Char) -> Boolean,
    ): String? =
        occurrences(text, "$name=").firstNotNullOfOrNull { at ->
            val start = at + name.length + 1
            val end = runEnd(text, start, valueChar)
            text.substring(start, end).takeIf {
                end > start && at > 0 && text[at - 1] in "?&"
            }
        }

    /** 分享文案里抠第一个 http(s) URL（原 `https?://[^\s<>"'，。；、）】]+`，小写协议才认） */
    fun firstHttpUrl(text: String): String? =
        occurrences(text, "http").firstNotNullOfOrNull { at ->
            val schemeEnd = when {
                text.startsWith("https://", at) -> at + "https://".length
                text.startsWith("http://", at) -> at + "http://".length
                else -> -1
            }
            val end = runEnd(text, maxOf(schemeEnd, at)) { char ->
                !isSpace(char) && char !in "<>\"'，。；、）】"
            }
            text.substring(at, end).takeIf { schemeEnd >= 0 && end > schemeEnd }
        }

    /** 独立出现的 404（原 `(?<![0-9])404(?![0-9])`）：前后都不是 ASCII 数字 */
    fun containsStandalone404(text: String): Boolean =
        occurrences(text, "404").any { at ->
            (at == 0 || !isDigit(text[at - 1])) &&
                (at + 3 >= text.length || !isDigit(text[at + 3]))
        }

    /** 解析服务错误占位音频（原 `/er{1,2}or\.mp3` 大小写不敏感）：/eror.mp3 与 /error.mp3 */
    fun containsErrorPlaceholderMp3(text: String): Boolean =
        indexOfIgnoreCase(text, "/eror.mp3") >= 0 ||
            indexOfIgnoreCase(text, "/error.mp3") >= 0
}

/** 超长截断加省略号：长度不超 [maxChars] 原样返回（问候文案标题收口） */
fun String.ellipsize(maxChars: Int): String =
    take(maxChars).let { shown ->
        (shown + "…").takeIf { length > maxChars } ?: this
    }
