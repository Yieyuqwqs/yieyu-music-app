package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.EqCurve
import com.yieyu.core.domain.model.EqCurves

/**
 * 31 段 EQ 预设的文件导入/导出（JSON）。
 *
 * 与已有预设结构兼容：一条预设就是 [EqCurve]（name + 31 个 gainsDb），
 * 校验走 [EqCurves.normalize] 同一套规则（段数必须 31、±12dB 夹回、
 * 名字清洗限长），导入进来的曲线和手存的曲线没有任何区别。
 *
 * 导出格式：
 * `{"format":"yieyu-eq-presets","version":1,"bands":31,
 *   "presets":[{"name":"…","gainsDb":[31 个数]}]}`
 * 导入还认两种宽容形态：单个预设对象 `{"name":…,"gainsDb":[…]}`、
 * 预设数组 `[{…},{…}]`。认不出的结构如实报错，不猜。
 *
 * domain 零序列化依赖，所以这里带一个只够用的 JSON 解析器；
 * 它只解析、不执行，输入上限 [MAX_INPUT_CHARS] 防超大文件卡死。
 */
object EqPresetJson {

    const val FORMAT = "yieyu-eq-presets"
    const val VERSION = 1
    const val MAX_INPUT_CHARS = 1_000_000
    const val MAX_PRESETS = 200

    sealed interface ImportResult {
        /**
         * 解析成功。[curves] 是可直接存的曲线（同名后者赢）；
         * [skipped] 是被跳过的条目及原因（逐条如实报，不静默丢）；
         * [clampedCount] 是增益被夹回 ±12dB 的条数。
         */
        data class Success(
            val curves: List<EqCurve>,
            val skipped: List<String>,
            val clampedCount: Int,
        ) : ImportResult

        /** 整份文件不可用，[reason] 是给用户看的原因 */
        data class Failure(val reason: String) : ImportResult
    }

    /** 导出：只导出合法曲线（normalize 后），顺序保持输入顺序 */
    fun export(curves: List<EqCurve>): String {
        val clean = EqCurves.normalizeAll(curves)
        return buildString {
            append("{\n  \"format\": \"").append(FORMAT).append("\",\n")
            append("  \"version\": ").append(VERSION).append(",\n")
            append("  \"bands\": ").append(EqCurves.BANDS).append(",\n")
            append("  \"presets\": [")
            append(
                clean.joinToString(",") { curve ->
                    "\n    {\"name\": ${quote(curve.name)}, \"gainsDb\": [" +
                        curve.gainsDb.joinToString(", ") { formatDb(it) } + "]}"
                },
            )
            clean.takeIf { it.isNotEmpty() }?.let { append("\n  ") }
            append("]\n}\n")
        }
    }

    fun import(text: String): ImportResult {
        // 输入卫语句表：首个命中的原因即整份失败
        listOf(
            text.isBlank() to "文件是空的",
            (text.length > MAX_INPUT_CHARS) to
                "文件太大（超过 1MB），不像 EQ 预设文件",
        ).firstOrNull { it.first }?.let { return ImportResult.Failure(it.second) }

        val root = try {
            JsonParser(text).parse()
        } catch (e: JsonException) {
            return ImportResult.Failure("JSON 解析失败：${e.message}")
        }
        val entries = when (val extracted = extractEntries(root)) {
            is EntriesResult.Failure -> return ImportResult.Failure(extracted.reason)
            is EntriesResult.Entries -> extracted.entries
        }
        listOf(
            entries.isEmpty() to "文件里没有预设",
            (entries.size > MAX_PRESETS) to
                "预设条数 ${entries.size} 超过上限 $MAX_PRESETS",
        ).firstOrNull { it.first }?.let { return ImportResult.Failure(it.second) }

        val outcomes = entries.mapIndexed { index, entry -> parseEntry(index, entry) }
        val skipped = outcomes.filterIsInstance<EntryOutcome.Skipped>()
            .map { it.reason }
        val merged = EqCurves.normalizeAll(
            outcomes.filterIsInstance<EntryOutcome.Accepted>().map { it.curve },
        )
        merged.takeIf { it.isNotEmpty() } ?: return ImportResult.Failure(
            "没有一条可用预设" +
                skipped.firstOrNull()?.let { "（$it）" }.orEmpty(),
        )
        return ImportResult.Success(
            curves = merged,
            skipped = skipped,
            clampedCount = outcomes.count { it.clamped },
        )
    }

    /** 顶层结构提取结果：条目列表，或整份失败原因 */
    private sealed interface EntriesResult {
        data class Entries(val entries: List<Any?>) : EntriesResult
        data class Failure(val reason: String) : EntriesResult
    }

    /**
     * 三种宽容形态归一成条目列表：带头对象 / 单个预设对象 / 预设数组。
     * 带头对象先过文件头校验表（format/version/bands，缺字段不拦）。
     */
    private fun extractEntries(root: Any?): EntriesResult = when (root) {
        is List<*> -> EntriesResult.Entries(root)
        is Map<*, *> -> {
            val format = root["format"]
            val version = (root["version"] as? Number)?.toInt()
            val bands = (root["bands"] as? Number)?.toInt()
            val headerFailure = listOf(
                (format != null && format != FORMAT) to
                    "不是夜雨 EQ 预设文件（format=$format）",
                (version != null && version > VERSION) to
                    "预设文件版本 $version 比本机支持的 $VERSION 新，先升级 App",
                (bands != null && bands != EqCurves.BANDS) to
                    "这是 $bands 段 EQ 的预设，本机是 ${EqCurves.BANDS} 段，套不上",
            ).firstOrNull { it.first }?.second
            when {
                headerFailure != null -> EntriesResult.Failure(headerFailure)
                else -> when (val presets = root["presets"]) {
                    is List<*> -> EntriesResult.Entries(presets)
                    null -> EntriesResult.Entries(listOf(root)) // 单个预设对象
                    else -> EntriesResult.Failure("presets 字段不是数组")
                }
            }
        }
        else -> EntriesResult.Failure("文件结构不对：顶层应该是对象或数组")
    }

    /** 单条预设的解析结果：可用曲线或跳过原因 */
    private sealed interface EntryOutcome {
        /** 增益是否被夹回过（名字清洗为空被跳过的条目也按原口径计数） */
        val clamped: Boolean

        data class Accepted(
            val curve: EqCurve,
            override val clamped: Boolean,
        ) : EntryOutcome

        data class Skipped(
            val reason: String,
            override val clamped: Boolean = false,
        ) : EntryOutcome
    }

    /** 单条校验卫语句链：每步不过即 Skipped，原因逐字与原实现一致 */
    private fun parseEntry(index: Int, entry: Any?): EntryOutcome {
        val label = "第 ${index + 1} 条"
        val obj = entry as? Map<*, *>
            ?: return EntryOutcome.Skipped("$label：不是预设对象")
        val name = (obj["name"] as? String)?.takeIf { it.isNotBlank() }
            ?: return EntryOutcome.Skipped("$label：没有名字")
        val rawGains = obj["gainsDb"] as? List<*>
            ?: return EntryOutcome.Skipped("「$name」：没有 gainsDb 数组")
        rawGains.takeIf { it.size == EqCurves.BANDS }
            ?: return EntryOutcome.Skipped(
                "「$name」：${rawGains.size} 段增益，本机要 ${EqCurves.BANDS} 段",
            )
        val gains = rawGains.map { (it as? Number)?.toFloat() }
            .takeIf { values -> values.all { it != null && it.isFinite() } }
            ?.filterNotNull()
            ?: return EntryOutcome.Skipped("「$name」：增益里有非数字/无穷值")
        val clamped = gains.any { it < -EqCurves.RANGE_DB || it > EqCurves.RANGE_DB }
        val curve = EqCurves.normalize(EqCurve(name = name, gainsDb = gains))
            ?: return EntryOutcome.Skipped("「$name」：名字清洗后为空", clamped)
        return EntryOutcome.Accepted(curve = curve, clamped = clamped)
    }

    private fun formatDb(value: Float): String {
        // 整数写整数、小数保留必要位：文件人能读、diff 干净
        val rounded = kotlin.math.round(value * 100f) / 100f
        return when (rounded) {
            rounded.toInt().toFloat() -> rounded.toInt().toString()
            else -> rounded.toString()
        }
    }

    /** JSON 字符串转义表；表外控制字符走 \uXXXX，其余原样 */
    private val JSON_ESCAPES = mapOf(
        '"' to "\\\"",
        '\\' to "\\\\",
        '\n' to "\\n",
        '\r' to "\\r",
        '\t' to "\\t",
    )

    private fun quote(text: String): String = buildString {
        append('"')
        for (c in text) {
            append(
                JSON_ESCAPES[c] ?: when {
                    c.code < 0x20 ->
                        "\\u" + c.code.toString(16).padStart(4, '0')
                    else -> c.toString()
                },
            )
        }
        append('"')
    }
}

private class JsonException(message: String) : Exception(message)

/**
 * 最小 JSON 解析器：对象/数组/字符串/数字/布尔/null。
 * 数字统一 Double；深度上限防嵌套炸栈。只为预设文件服务，
 * 不做通用 JSON 库的事。
 */
private class JsonParser(private val text: String) {
    private var pos = 0

    fun parse(): Any? {
        val value = value(depth = 0)
        skipWhitespace()
        guard(pos == text.length) { "第 $pos 个字符后有多余内容" }
        return value
    }

    private fun fail(message: String): Nothing = throw JsonException(message)

    /** 卫语句：[condition] 不成立即以 [message] 失败 */
    private fun guard(condition: Boolean, message: () -> String) {
        condition.takeIf { it } ?: fail(message())
    }

    private fun skipWhitespace() {
        while (pos < text.length && text[pos] in " \t\r\n") pos++
    }

    private fun peek(): Char {
        skipWhitespace()
        return text.getOrNull(pos) ?: fail("文件提前结束")
    }

    /** 当前字符必须是 [expected]（不消费），否则以 [message] 失败 */
    private fun requirePeek(expected: Char, message: () -> String) {
        guard(peek() == expected, message)
    }

    /** 当前字符必须是 [expected] 并消费它，否则以 [message] 失败 */
    private fun expect(expected: Char, message: () -> String) {
        requirePeek(expected, message)
        pos++
    }

    private fun value(depth: Int): Any? {
        guard(depth <= MAX_DEPTH) { "嵌套太深" }
        return when (val c = peek()) {
            '{' -> obj(depth)
            '[' -> array(depth)
            '"' -> string()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            '-' -> number()
            else -> when {
                c.isDigit() -> number()
                else -> fail("第 $pos 个字符 '$c' 不是合法 JSON")
            }
        }
    }

    private fun literal(word: String, result: Any?): Any? {
        guard(text.startsWith(word, pos)) { "第 $pos 个字符处不是 $word" }
        pos += word.length
        return result
    }

    /**
     * 容器元素后的分隔符：逗号返回 false（还有下一个），
     * [close] 返回 true（容器结束），其余以 [message] 失败。
     */
    private fun consumeSeparator(close: Char, message: () -> String): Boolean =
        when (peek()) {
            ',' -> false.also { pos++ }
            close -> true.also { pos++ }
            else -> fail(message())
        }

    private fun obj(depth: Int): Map<String, Any?> {
        pos++ // {
        val map = LinkedHashMap<String, Any?>()
        (peek() == '}').takeIf { it }?.let {
            pos++
            return map
        }
        while (true) {
            requirePeek('"') { "对象键必须是字符串（第 $pos 个字符）" }
            val key = string()
            expect(':') { "键 \"$key\" 后缺冒号" }
            map[key] = value(depth + 1)
            consumeSeparator('}') { "对象里第 $pos 个字符处应是逗号或 }" }
                .takeIf { it }?.let { return map }
        }
    }

    private fun array(depth: Int): List<Any?> {
        pos++ // [
        val list = ArrayList<Any?>()
        (peek() == ']').takeIf { it }?.let {
            pos++
            return list
        }
        while (true) {
            list += value(depth + 1)
            consumeSeparator(']') { "数组里第 $pos 个字符处应是逗号或 ]" }
                .takeIf { it }?.let { return list }
        }
    }

    private fun string(): String {
        pos++ // "
        val out = StringBuilder()
        while (true) {
            val c = text.getOrNull(pos++) ?: fail("字符串没闭合")
            when (c) {
                '"' -> return out.toString()
                '\\' -> out.append(escape())
                else -> out.append(c)
            }
        }
    }

    /** 反斜杠后的一个转义字符（\uXXXX 在此展开） */
    private fun escape(): Char {
        val e = text.getOrNull(pos++) ?: fail("转义没写完")
        return when (e) {
            'u' -> unicodeEscape()
            else -> ESCAPES[e] ?: fail("不认识的转义 \\$e")
        }
    }

    private fun unicodeEscape(): Char {
        guard(pos + 4 <= text.length) { "\\u 转义不完整" }
        val hex = text.substring(pos, pos + 4)
        val code = hex.toIntOrNull(16) ?: fail("\\u 后不是十六进制：$hex")
        pos += 4
        return code.toChar()
    }

    /** 当前字符在 [chars] 中则消费并返回 true */
    private fun consumeIf(chars: String): Boolean =
        (pos < text.length && text[pos] in chars).also { matched ->
            matched.takeIf { it }?.let { pos++ }
        }

    private fun consumeDigits() {
        while (pos < text.length && text[pos].isDigit()) pos++
    }

    private fun number(): Double {
        val start = pos
        consumeIf("-")
        consumeDigits()
        consumeIf(".").takeIf { it }?.let { consumeDigits() }
        consumeIf("eE").takeIf { it }?.let {
            consumeIf("+-")
            consumeDigits()
        }
        val raw = text.substring(start, pos)
        return raw.toDoubleOrNull() ?: fail("数字不合法：$raw")
    }

    private companion object {
        const val MAX_DEPTH = 32

        /** 单字符转义表（\uXXXX 除外，见 unicodeEscape） */
        val ESCAPES = mapOf(
            '"' to '"',
            '\\' to '\\',
            '/' to '/',
            'b' to '\b',
            'f' to '\u000C',
            'n' to '\n',
            'r' to '\r',
            't' to '\t',
        )
    }
}
