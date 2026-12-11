package com.yieyu.core.nativebridge

import com.yieyu.core.domain.lyric.LyricParser
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.LyricWord
import javax.inject.Inject

/**
 * C 解析器实现。JNI 不可用或解析失败时返回空 Lyric，
 * 由 :core:network 的 Kotlin 解析兜底（数据层负责降级）。
 *
 * 失败与"无歌词"在 domain 接口上都只能是空 Lyric，但本类把最近一次
 * 结果记在 [lastFailure] / [lastPossiblyTruncated]，自检/日志可区分。
 */
class NativeLyricParser @Inject constructor() : LyricParser {

    /** 最近一次解析失败原因；成功/无歌词时为 null */
    @Volatile
    var lastFailure: String? = null
        private set

    /** 最近一次解析是否可能被 native 上限截断 */
    @Volatile
    var lastPossiblyTruncated: Boolean = false
        private set

    override fun parse(raw: String?): Lyric =
        when (val result = LyricBridge.parseResult(raw)) {
            is LyricBridge.LyricParseResult.Success -> {
                lastFailure = null
                lastPossiblyTruncated = result.possiblyTruncated
                // 稳定排序：native 按出现顺序返回，乱序时间标签也要排好；
                // 相同时间的行保持原顺序（重复副歌不串位）
                Lyric(
                    result.entries
                        .sortedBy { it.first }
                        .map { (timeMs, text) -> LyricLine(timeMs = timeMs, text = text) },
                )
            }
            is LyricBridge.LyricParseResult.Failure -> {
                lastFailure = result.reason
                lastPossiblyTruncated = false
                Lyric.EMPTY
            }
            LyricBridge.LyricParseResult.Empty -> {
                lastFailure = null
                lastPossiblyTruncated = false
                Lyric.EMPTY
            }
        }

    /**
     * 逐字歌词。C 侧已经按"字块"铺平且保持出现顺序，这里分组。
     *
     * 分组规则（旧实现用 (lineStartMs, lineText) 做全局键会把不同行合并）：
     * 只合并**连续**同键字块；同时间同文本的重复行（副歌）即使相邻出现，
     * 字块时间会从头开始（wordStart 回退），据此断开成新行。
     * 最后按行时间稳定排序，行内字块按开始时间稳定排序。
     */
    override fun parseYrc(raw: String?): Lyric =
        when (val result = LyricBridge.parseYrcResult(raw)) {
            is LyricBridge.LyricParseResult.Success -> {
                lastFailure = null
                lastPossiblyTruncated = result.possiblyTruncated
                groupYrcWords(result.entries)
            }
            is LyricBridge.LyricParseResult.Failure -> {
                lastFailure = result.reason
                lastPossiblyTruncated = false
                Lyric.EMPTY
            }
            LyricBridge.LyricParseResult.Empty -> {
                lastFailure = null
                lastPossiblyTruncated = false
                Lyric.EMPTY
            }
        }

    companion object {
        /** 纯逻辑分组，单测直接验证（不依赖 so） */
        internal fun groupYrcWords(entries: List<LyricBridge.RawYrcWord>): Lyric {
            if (entries.isEmpty()) return Lyric.EMPTY
            val lines = mutableListOf<LyricLine>()
            var currentKey: Pair<Long, String>? = null
            var currentWords = mutableListOf<LyricWord>()
            var lastWordStart = Long.MIN_VALUE

            fun flushLine() {
                val key = currentKey ?: return
                lines += LyricLine(
                    timeMs = key.first,
                    text = key.second,
                    words = currentWords.sortedBy { it.startMs },
                )
                currentWords = mutableListOf()
            }

            for (word in entries) {
                val key = word.lineStartMs to word.lineText
                val sameLine = key == currentKey && word.wordStartMs >= lastWordStart
                if (!sameLine) {
                    flushLine()
                    currentKey = key
                }
                currentWords += LyricWord(
                    text = word.wordText,
                    startMs = word.wordStartMs,
                    durationMs = word.wordDurationMs.coerceAtLeast(0L),
                )
                lastWordStart = word.wordStartMs
            }
            flushLine()
            return Lyric(lines.sortedBy { it.timeMs })
        }
    }
}
