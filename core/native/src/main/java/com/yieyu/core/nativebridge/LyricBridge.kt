package com.yieyu.core.nativebridge

/**
 * LRC 解析的 JNI 出口（C 实现：core/native/src/main/cpp/lrc_parser.c）。
 * so 不可用时返回空列表，由上层回落到 Kotlin 解析。
 */
object LyricBridge {

    private const val LIBRARY_NAME = "yieyu_native"
    private const val SEPARATOR = '\u0001'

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

    /** 返回 (timeMs, text)；失败返回空列表 */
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

    private external fun nativeParseLrc(raw: String): Array<String>
}
