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
            clean.forEachIndexed { index, curve ->
                if (index > 0) append(',')
                append("\n    {\"name\": ").append(quote(curve.name))
                append(", \"gainsDb\": [")
                append(curve.gainsDb.joinToString(", ") { formatDb(it) })
                append("]}")
            }
            if (clean.isNotEmpty()) append('\n').append("  ")
            append("]\n}\n")
        }
    }

    fun import(text: String): ImportResult {
        if (text.isBlank()) return ImportResult.Failure("文件是空的")
        if (text.length > MAX_INPUT_CHARS) {
            return ImportResult.Failure("文件太大（超过 1MB），不像 EQ 预设文件")
        }
        val root = try {
            JsonParser(text).parse()
        } catch (e: JsonException) {
            return ImportResult.Failure("JSON 解析失败：${e.message}")
        }
        val entries: List<Any?> = when (root) {
            is Map<*, *> -> {
                val format = root["format"]
                if (format != null && format != FORMAT) {
                    return ImportResult.Failure("不是夜雨 EQ 预设文件（format=$format）")
                }
                val version = (root["version"] as? Number)?.toInt()
                if (version != null && version > VERSION) {
                    return ImportResult.Failure(
                        "预设文件版本 $version 比本机支持的 $VERSION 新，先升级 App",
                    )
                }
                val bands = (root["bands"] as? Number)?.toInt()
                if (bands != null && bands != EqCurves.BANDS) {
                    return ImportResult.Failure(
                        "这是 $bands 段 EQ 的预设，本机是 ${EqCurves.BANDS} 段，套不上",
                    )
                }
                when (val presets = root["presets"]) {
                    is List<*> -> presets
                    null -> listOf(root) // 单个预设对象
                    else -> return ImportResult.Failure("presets 字段不是数组")
                }
            }
            is List<*> -> root
            else -> return ImportResult.Failure("文件结构不对：顶层应该是对象或数组")
        }
        if (entries.isEmpty()) return ImportResult.Failure("文件里没有预设")
        if (entries.size > MAX_PRESETS) {
            return ImportResult.Failure("预设条数 ${entries.size} 超过上限 $MAX_PRESETS")
        }

        val curves = ArrayList<EqCurve>()
        val skipped = ArrayList<String>()
        var clamped = 0
        entries.forEachIndexed { index, entry ->
            val label = "第 ${index + 1} 条"
            val obj = entry as? Map<*, *>
            if (obj == null) {
                skipped += "$label：不是预设对象"
                return@forEachIndexed
            }
            val name = obj["name"] as? String
            if (name.isNullOrBlank()) {
                skipped += "$label：没有名字"
                return@forEachIndexed
            }
            val rawGains = obj["gainsDb"] as? List<*>
            if (rawGains == null) {
                skipped += "「$name」：没有 gainsDb 数组"
                return@forEachIndexed
            }
            if (rawGains.size != EqCurves.BANDS) {
                skipped += "「$name」：${rawGains.size} 段增益，本机要 ${EqCurves.BANDS} 段"
                return@forEachIndexed
            }
            val gains = ArrayList<Float>(EqCurves.BANDS)
            var badNumber = false
            for (value in rawGains) {
                val number = (value as? Number)?.toFloat()
                if (number == null || !number.isFinite()) {
                    badNumber = true
                    break
                }
                gains += number
            }
            if (badNumber) {
                skipped += "「$name」：增益里有非数字/无穷值"
                return@forEachIndexed
            }
            if (gains.any { it < -EqCurves.RANGE_DB || it > EqCurves.RANGE_DB }) {
                clamped++
            }
            val curve = EqCurves.normalize(EqCurve(name = name, gainsDb = gains))
            if (curve == null) {
                skipped += "「$name」：名字清洗后为空"
            } else {
                curves += curve
            }
        }
        val merged = EqCurves.normalizeAll(curves)
        if (merged.isEmpty()) {
            return ImportResult.Failure(
                "没有一条可用预设" +
                    if (skipped.isEmpty()) "" else "（${skipped.first()}）",
            )
        }
        return ImportResult.Success(
            curves = merged,
            skipped = skipped,
            clampedCount = clamped,
        )
    }

    private fun formatDb(value: Float): String {
        // 整数写整数、小数保留必要位：文件人能读、diff 干净
        val rounded = kotlin.math.round(value * 100f) / 100f
        return if (rounded == rounded.toInt().toFloat()) {
            rounded.toInt().toString()
        } else {
            rounded.toString()
        }
    }

    private fun quote(text: String): String = buildString {
        append('"')
        for (c in text) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) {
                    append("\\u").append(c.code.toString(16).padStart(4, '0'))
                } else {
                    append(c)
                }
            }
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
        if (pos != text.length) fail("第 $pos 个字符后有多余内容")
        return value
    }

    private fun fail(message: String): Nothing = throw JsonException(message)

    private fun skipWhitespace() {
        while (pos < text.length && text[pos] in " \t\r\n") pos++
    }

    private fun peek(): Char {
        skipWhitespace()
        if (pos >= text.length) fail("文件提前结束")
        return text[pos]
    }

    private fun value(depth: Int): Any? {
        if (depth > MAX_DEPTH) fail("嵌套太深")
        return when (val c = peek()) {
            '{' -> obj(depth)
            '[' -> array(depth)
            '"' -> string()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            else -> if (c == '-' || c.isDigit()) {
                number()
            } else {
                fail("第 $pos 个字符 '$c' 不是合法 JSON")
            }
        }
    }

    private fun literal(word: String, result: Any?): Any? {
        if (!text.startsWith(word, pos)) fail("第 $pos 个字符处不是 $word")
        pos += word.length
        return result
    }

    private fun obj(depth: Int): Map<String, Any?> {
        pos++ // {
        val map = LinkedHashMap<String, Any?>()
        if (peek() == '}') {
            pos++
            return map
        }
        while (true) {
            if (peek() != '"') fail("对象键必须是字符串（第 $pos 个字符）")
            val key = string()
            if (peek() != ':') fail("键 \"$key\" 后缺冒号")
            pos++
            map[key] = value(depth + 1)
            when (peek()) {
                ',' -> pos++
                '}' -> {
                    pos++
                    return map
                }
                else -> fail("对象里第 $pos 个字符处应是逗号或 }")
            }
        }
    }

    private fun array(depth: Int): List<Any?> {
        pos++ // [
        val list = ArrayList<Any?>()
        if (peek() == ']') {
            pos++
            return list
        }
        while (true) {
            list += value(depth + 1)
            when (peek()) {
                ',' -> pos++
                ']' -> {
                    pos++
                    return list
                }
                else -> fail("数组里第 $pos 个字符处应是逗号或 ]")
            }
        }
    }

    private fun string(): String {
        pos++ // "
        val out = StringBuilder()
        while (true) {
            if (pos >= text.length) fail("字符串没闭合")
            val c = text[pos++]
            when (c) {
                '"' -> return out.toString()
                '\\' -> {
                    if (pos >= text.length) fail("转义没写完")
                    when (val e = text[pos++]) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (pos + 4 > text.length) fail("\\u 转义不完整")
                            val hex = text.substring(pos, pos + 4)
                            val code = hex.toIntOrNull(16)
                                ?: fail("\\u 后不是十六进制：$hex")
                            out.append(code.toChar())
                            pos += 4
                        }
                        else -> fail("不认识的转义 \\$e")
                    }
                }
                else -> out.append(c)
            }
        }
    }

    private fun number(): Double {
        val start = pos
        if (pos < text.length && text[pos] == '-') pos++
        while (pos < text.length && text[pos].isDigit()) pos++
        if (pos < text.length && text[pos] == '.') {
            pos++
            while (pos < text.length && text[pos].isDigit()) pos++
        }
        if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
            pos++
            if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
            while (pos < text.length && text[pos].isDigit()) pos++
        }
        val raw = text.substring(start, pos)
        return raw.toDoubleOrNull() ?: fail("数字不合法：$raw")
    }

    private companion object {
        const val MAX_DEPTH = 32
    }
}
