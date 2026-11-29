package com.yieyu.core.nativebridge

/**
 * LRC / yrc 解析的 JNI 出口（C 实现：core/native/src/main/cpp/lrc_parser.c）。
 * so 不可用时返回空列表，由上层回落到纯 Kotlin 解析。
 */
object LyricBridge {

    private const val LIBRARY_NAME = "yieyu_native"
    private const val SEPARATOR = '\u0001'

    /** 一个逐字片段：同一行的多个片段共享 [lineText] */
    data class RawYrcWord(
        val lineStartMs: Long,
        val lineText: String,
        val wordStartMs: Long,
        val wordDurationMs: Long,
        val wordText: String,
    )

    val isAvailable: Boolean
    private val loadError: String?

    init {
        var ok = false
        var error: String? = null
        try {
            System.loadLibrary(LIBRARY_NAME)
            ok = true
        } catch (t: Throwable) {
            error = t.message ?: t.javaClass.simpleName
        }
        isAvailable = ok
        loadError = error
    }

    fun loadError(): String? = loadError

    /** 行级 LRC：返回 (timeMs, text)；失败返回空列表 */
    fun parse(raw: String?): List<Pair<Long, String>> {
        if (!isAvailable || raw.isNullOrBlank()) return emptyList()
        return try {
            nativeParseLrc(raw).mapNotNull { entry ->
                val index = entry.indexOf(SEPARATOR)
                if (index <= 0) return@mapNotNull null
                val timeMs = entry.substring(0, index).toLongOrNull() ?: return@mapNotNull null
                timeMs to entry.substring(index + 1)
            }
        } catch (t: Throwable) {
            emptyList()
        }
    }

    /**
     * 逐字 yrc：每条是一个字块。
     *
     * 字段顺序由 C 侧 snprintf 固定：行开始ms ␁ 行文本 ␁ 字开始ms ␁ 字时长ms ␁ 字文本。
     * 任一字段解析失败就丢掉这个字块，不让一条脏数据毁掉整首歌词。
     */
    fun parseYrc(raw: String?): List<RawYrcWord> {
        if (!isAvailable || raw.isNullOrBlank()) return emptyList()
        return try {
            nativeParseYrc(raw).mapNotNull { entry ->
                val parts = entry.split(SEPARATOR)
                if (parts.size < 5) return@mapNotNull null
                val lineStart = parts[0].toLongOrNull() ?: return@mapNotNull null
                val wordStart = parts[2].toLongOrNull() ?: return@mapNotNull null
                val wordDuration = parts[3].toLongOrNull() ?: 0L
                RawYrcWord(
                    lineStartMs = lineStart,
                    lineText = parts[1],
                    wordStartMs = wordStart,
                    wordDurationMs = wordDuration,
                    wordText = parts[4],
                )
            }
        } catch (t: Throwable) {
            emptyList()
        }
    }

    private external fun nativeParseLrc(raw: String): Array<String>

    private external fun nativeParseYrc(raw: String): Array<String>
}
