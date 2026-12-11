package com.yieyu.core.nativebridge

/**
 * LRC / yrc 解析的 JNI 出口（C 实现：core/native/src/main/cpp/lrc_parser.c）。
 *
 * 错误模型（旧实现吞全部 Throwable 返回空，无法区分）：
 * - [LyricParseResult.Empty]：没有歌词（入参为空 / 文本里没有时间标签）；
 * - [LyricParseResult.Failure]：解析失败（so 不可用、缺符号、入参超限、
 *   native 返回的条目全部畸形）——上层应回落 Kotlin 解析并可记录原因；
 * - [LyricParseResult.Success]：解析成功，[LyricParseResult.Success.possiblyTruncated]
 *   表示可能撞上 native 上限被截断（见下）。
 * OOM 等 Error 不吞，原样上抛。
 *
 * 截断契约假设（与 native 批次待对齐）：
 * 现 native 上限 LRC 1024 行 / YRC 4096 字块，返回条数达到上限即视为
 * "可能截断"（恰好等于上限未截断也会误报，宁可提示不可静默丢词）。
 * native 在数组末尾追加哨兵条目 `"\u0001TRUNCATED"`，
 * 本层识别并透传 possiblyTruncated=true；条数达上限的启发式判断作为兜底。
 */
object LyricBridge {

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

    /**
     * 解码 native 的 LRC 条目（`timeMs␁text`）。
     * 只按**第一个**分隔符切分，文本里含 \u0001 也不会错位。
     * 纯逻辑，单测可直接喂条目验证（不依赖 so）。
     */
    internal fun decodeLrcEntries(
        entries: Array<String>,
    ): LyricParseResult<List<Pair<Long, String>>> {
        var truncated = entries.size >= MAX_LRC_LINES
        val lines = ArrayList<Pair<Long, String>>(entries.size)
        var malformed = 0
        for (entry in entries) {
            if (entry == TRUNCATED_SENTINEL) {
                truncated = true
                continue
            }
            val index = entry.indexOf(SEPARATOR)
            val timeMs = if (index > 0) entry.substring(0, index).toLongOrNull() else null
            if (timeMs == null) {
                malformed++
                continue
            }
            lines += timeMs.coerceAtLeast(0L) to entry.substring(index + 1)
        }
        return when {
            lines.isNotEmpty() -> LyricParseResult.Success(lines, truncated)
            entries.isEmpty() -> LyricParseResult.Empty
            else -> LyricParseResult.Failure("native 返回 $malformed 条畸形 LRC 条目")
        }
    }

    /**
     * 解码 native 的 YRC 条目（`行开始ms␁行文本␁字开始ms␁字时长ms␁字文本`）。
     *
     * 行文本/字文本含 \u0001 时旧实现按 split 硬切会错位。这里按结构定位：
     * 首段必须是行开始时间，其后找第一对相邻的"字开始/字时长"数字段，
     * 数字段之前的全部拼回行文本、之后的全部拼回字文本（分隔符原样保留）。
     * 残余歧义：行文本里恰好含 `␁数字␁数字␁` 仍可能误判——彻底解决需要
     * native 改结构化/转义格式，已在报告中列为待对齐项。
     */
    internal fun decodeYrcEntries(
        entries: Array<String>,
    ): LyricParseResult<List<RawYrcWord>> {
        var truncated = entries.size >= MAX_YRC_ENTRIES
        val words = ArrayList<RawYrcWord>(entries.size)
        var malformed = 0
        for (entry in entries) {
            if (entry == TRUNCATED_SENTINEL) {
                truncated = true
                continue
            }
            val word = decodeYrcEntry(entry)
            if (word == null) malformed++ else words += word
        }
        return when {
            words.isNotEmpty() -> LyricParseResult.Success(words, truncated)
            entries.isEmpty() -> LyricParseResult.Empty
            else -> LyricParseResult.Failure("native 返回 $malformed 条畸形 YRC 条目")
        }
    }

    private fun decodeYrcEntry(entry: String): RawYrcWord? {
        val parts = entry.split(SEPARATOR)
        if (parts.size < 5) return null
        val lineStart = parts[0].toLongOrNull() ?: return null
        // i = 字开始段下标；i>=2 且 parts[i]/parts[i+1] 都是数字、其后至少还有字文本段
        for (i in 2..parts.size - 3) {
            val wordStart = parts[i].toLongOrNull() ?: continue
            val wordDuration = parts[i + 1].toLongOrNull() ?: continue
            if (wordStart < 0L || wordDuration < 0L) continue
            return RawYrcWord(
                lineStartMs = lineStart.coerceAtLeast(0L),
                lineText = parts.subList(1, i).joinToString(SEPARATOR.toString()),
                wordStartMs = wordStart,
                wordDurationMs = wordDuration,
                wordText = parts.subList(i + 2, parts.size)
                    .joinToString(SEPARATOR.toString()),
            )
        }
        return null
    }

    private external fun nativeParseLrc(raw: String): Array<String>

    private external fun nativeParseYrc(raw: String): Array<String>
}
