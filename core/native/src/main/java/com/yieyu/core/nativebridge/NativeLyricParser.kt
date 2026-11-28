package com.yieyu.core.nativebridge

import com.yieyu.core.domain.lyric.LyricParser
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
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
}
