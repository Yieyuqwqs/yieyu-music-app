package com.yieyu.core.nativebridge

/** LRC / yrc 解析的 JNI 出口（C 实现：core/native/src/main/cpp/lrc
 * _parser.c）。 */
object LyricBridge {
    init { NativeBindTable.ensure() }

    private const val LIBRARY_NAME = "yieyu_native"
    private const val SEPARATOR = '\u0001'

    /** 与 lrc_parser.h 的上限一致；条数达到上限视为可能截断 */
    internal const val MAX_LRC_LINES = 1024
    internal const val MAX_YRC_ENTRIES = 4096

    /** 入参上限：正常歌词远小于此，超限视为脏数据直接失败，不喂 native */
    internal const val MAX_RAW_CHARS = 1_000_000

    /** native 截断哨兵（预留契约，见类注释） */
    private const val TRUNCATED_SENTINEL = "\u0001TRUNCATED"

    /** 一个逐字片段：同一行的多个片段共享 [lineText] */
    data class RawYrcWord(
        val lineStartMs: Long,
        val lineText: String,
        val wordStartMs: Long,
        val wordDurationMs: Long,
        val wordText: String,
    )

    sealed interface LyricParseResult<out T> {
        data class Success<T>(
            val entries: T,
            val possiblyTruncated: Boolean = false,
        ) : LyricParseResult<T>

        /** 没有歌词（不是错误） */
        data object Empty : LyricParseResult<Nothing>

        /** 解析失败，[reason] 给日志/自检用 */
        data class Failure(val reason: String) : LyricParseResult<Nothing>
    }

    val isAvailable: Boolean
    private val loadError: String?

    /** 缺符号等致命链接错误；非 null 后直接 Failure，不重复抛 */
    @Volatile
    private var symbolError: String? = null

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

    fun loadError(): String? = loadError ?: symbolError

    /** 行级 LRC：返回 (timeMs, text)；无歌词/失败都返回空（兼容旧调用方） */
    fun parse(raw: String?): List<Pair<Long, String>> =
        when (val result = parseResult(raw)) {
            is LyricParseResult.Success -> result.entries
            else -> emptyList()
        }

    /** 逐字 yrc：每条是一个字块；无歌词/失败都返回空（兼容旧调用方） */
    fun parseYrc(raw: String?): List<RawYrcWord> =
        when (val result = parseYrcResult(raw)) {
            is LyricParseResult.Success -> result.entries
            else -> emptyList()
        }

    fun parseResult(raw: String?): LyricParseResult<List<Pair<Long, String>>> {
        precheck(raw)?.let { return it }
        val entries = try {
            nativeParseLrc(raw!!)
        } catch (e: LinkageError) {
            symbolError = e.message ?: e.javaClass.simpleName
            return LyricParseResult.Failure("native 符号缺失: $symbolError")
        } catch (e: RuntimeException) {
            return LyricParseResult.Failure("native 解析异常: ${e.message}")
        }
        return decodeLrcEntries(entries)
    }

    fun parseYrcResult(raw: String?): LyricParseResult<List<RawYrcWord>> {
        precheck(raw)?.let { return it }
        val entries = try {
            nativeParseYrc(raw!!)
        } catch (e: LinkageError) {
            symbolError = e.message ?: e.javaClass.simpleName
            return LyricParseResult.Failure("native 符号缺失: $symbolError")
        } catch (e: RuntimeException) {
            return LyricParseResult.Failure("native 解析异常: ${e.message}")
        }
        return decodeYrcEntries(entries)
    }

    /** 入参校验：null/空白=无歌词；超限/so 不可用=失败 */
    private fun precheck(raw: String?): LyricParseResult<Nothing>? = when {
        raw.isNullOrBlank() -> LyricParseResult.Empty
        raw.length > MAX_RAW_CHARS ->
            LyricParseResult.Failure("歌词文本超限: ${raw.length} > $MAX_RAW_CHARS")
        !isAvailable ->
            LyricParseResult.Failure("native 库不可用: ${loadError ?: "未知"}")
        symbolError != null ->
            LyricParseResult.Failure("native 符号缺失: $symbolError")
        else -> null
    }

    /** 解码 native 的 LRC 条目（`timeMs␁text`）。只按第一个分隔符切分，
     * 文本里含 \u0001 也不会错位。纯逻辑，单测可直接喂条目验证（不依赖 so）。 */
    internal fun decodeLrcEntries(
        entries: Array<String>,
    ): LyricParseResult<List<Pair<Long, String>>> {
        val truncated = entries.size >= MAX_LRC_LINES ||
            entries.any { it == TRUNCATED_SENTINEL }
        val parsed = entries.filterNot { it == TRUNCATED_SENTINEL }.map { entry ->
            val index = entry.indexOf(SEPARATOR)
            entry.takeIf { index > 0 }
                ?.substring(0, index)?.toLongOrNull()
                ?.let { it.coerceAtLeast(0L) to entry.substring(index + 1) }
        }
        val lines = parsed.filterNotNull()
        val malformed = parsed.count { it == null }
        return when {
            lines.isNotEmpty() -> LyricParseResult.Success(lines, truncated)
            entries.isEmpty() -> LyricParseResult.Empty
            else -> LyricParseResult.Failure("native 返回 $malformed 条畸形 LRC 条目")
        }
    }

    /** 解码 native 的 YRC 条目（`行开始ms␁行文本␁字开始ms␁字时长ms␁字文本`）。行文本/字文
     * 本含 \u0001 时旧实现按 split 硬切会错位。 */
    internal fun decodeYrcEntries(
        entries: Array<String>,
    ): LyricParseResult<List<RawYrcWord>> {
        val truncated = entries.size >= MAX_YRC_ENTRIES ||
            entries.any { it == TRUNCATED_SENTINEL }
        val parsed = entries.filterNot { it == TRUNCATED_SENTINEL }
            .map { decodeYrcEntry(it) }
        val words = parsed.filterNotNull()
        val malformed = parsed.count { it == null }
        return when {
            words.isNotEmpty() -> LyricParseResult.Success(words, truncated)
            entries.isEmpty() -> LyricParseResult.Empty
            else -> LyricParseResult.Failure("native 返回 $malformed 条畸形 YRC 条目")
        }
    }

    private fun decodeYrcEntry(entry: String): RawYrcWord? {
        val parts = entry.split(SEPARATOR).takeIf { it.size >= 5 } ?: return null
        val lineStart = parts[0].toLongOrNull() ?: return null
        // i = 字开始段下标；i>=2 且 parts[i]/parts[i+1] 都是数字、其后至少还有字文本段
        return (2..parts.size - 3).firstNotNullOfOrNull { i ->
            val wordStart = parts[i].toLongOrNull()
            val wordDuration = parts[i + 1].toLongOrNull()
            listOfNotNull(wordStart, wordDuration)
                .takeIf { it.size == 2 && it.all { value -> value >= 0L } }
                ?.let { (start, duration) ->
                    RawYrcWord(
                        lineStartMs = lineStart.coerceAtLeast(0L),
                        lineText = parts.subList(1, i)
                            .joinToString(SEPARATOR.toString()),
                        wordStartMs = start,
                        wordDurationMs = duration,
                        wordText = parts.subList(i + 2, parts.size)
                            .joinToString(SEPARATOR.toString()),
                    )
                }
        }
    }

    private external fun nativeParseLrc(raw: String): Array<String>

    private external fun nativeParseYrc(raw: String): Array<String>
}
