package com.yieyu.core.domain.model

/** 反斜杠转义编解码（几个行式文本格式共用，区别只在转义表）：[escapes] 是「原字符 -> 反斜杠后字符」，
 * 反斜杠自身必须在表里。 */
internal class BackslashCodec(private val escapes: Map<Char, Char>) {

    private val unescapes: Map<Char, Char> =
        escapes.entries.associate { (raw, code) -> code to raw }

    fun escape(value: String): String = buildString(value.length) {
        for (char in value) {
            append(escapes[char]?.let { "\\$it" } ?: char.toString())
        }
    }

    fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val char = value[i]
            val raw = char.takeIf { it == '\\' }?.let { unescapes[value.getOrNull(i + 1)] }
            out.append(raw ?: char)
            i += raw?.let { 2 } ?: 1
        }
        return out.toString()
    }
}

/** 制表符分隔的行式格式共用转义表：\\ \t \n \r */
internal val TabFieldCodec = BackslashCodec(
    mapOf('\\' to '\\', '\t' to 't', '\n' to 'n', '\r' to 'r'),
)
