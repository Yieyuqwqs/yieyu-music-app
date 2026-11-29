package com.yieyu.core.nativebridge

import com.yieyu.core.domain.lyric.LyricParser
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.LyricWord
import javax.inject.Inject

/**
 * C 解析器实现。JNI 不可用或解析失败时返回空 Lyric，
 * 由 :core:network 的 Kotlin 解析兜底（数据层负责降级）。
 */
class NativeLyricParser @Inject constructor() : LyricParser {

    override fun parse(raw: String?): Lyric {
        val entries = LyricBridge.parse(raw)
        if (entries.isEmpty()) return Lyric.EMPTY
        return Lyric(entries.map { (timeMs, text) -> LyricLine(timeMs = timeMs, text = text) })
    }

    /**
     * 逐字歌词。C 侧已经按"字块"铺平，这里只做分组：
     * 行开始时间 + 行文本相同的就是同一行。
     */
    override fun parseYrc(raw: String?): Lyric {
        val entries = LyricBridge.parseYrc(raw)
        if (entries.isEmpty()) return Lyric.EMPTY

        val grouped = LinkedHashMap<Pair<Long, String>, MutableList<LyricWord>>()
        entries.forEach { word ->
            val key = word.lineStartMs to word.lineText
            grouped.getOrPut(key) { mutableListOf() } += LyricWord(
                text = word.wordText,
                startMs = word.wordStartMs,
                durationMs = word.wordDurationMs,
            )
        }
        if (grouped.isEmpty()) return Lyric.EMPTY

        return Lyric(
            grouped.map { (key, words) ->
                LyricLine(timeMs = key.first, text = key.second, words = words)
            },
        )
    }
}
