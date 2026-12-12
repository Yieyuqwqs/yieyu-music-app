package com.yieyu.core.domain.model

/**
 * 反斜杠转义编解码（几个行式文本格式共用，区别只在转义表）：
 * [escapes] 是「原字符 -> 反斜杠后字符」，反斜杠自身必须在表里。
 * 解码时表外转义原样保留反斜杠（旧数据/手改文件不被吞字符），
 * 末尾孤反斜杠也原样保留。
 */
internal class BackslashCodec(private val escapes: Map<Char, Char>) {

    private val unescapes: Map<Char, Char> =
        escapes.entries.associate { (raw, code) -> code to raw }

    fun escape(value: String): String = buildString(value.length) {
        for (char in value) {
            val code = escapes[char]
            if (code == null) {
                append(char)
            } else {
                append('\\')
                append(code)
            }
        }
    }

    fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val char = value[i]
            val raw = if (char == '\\' && i + 1 < value.length) {
                unescapes[value[i + 1]]
            } else {
                null
            }
            if (raw == null) {
                out.append(char)
                i++
            } else {
                out.append(raw)
                i += 2
            }
        }
        return out.toString()
    }
}

/** 制表符分隔的行式格式共用转义表：\\ \t \n \r */
internal val TabFieldCodec = BackslashCodec(
    mapOf('\\' to '\\', '\t' to 't', '\n' to 'n', '\r' to 'r'),
)
