package com.yieyu.core.domain.lyric

import com.yieyu.core.domain.model.Lyric

/** 歌词解析端口。实现可以是 C（JNI，见 :core:native），
 * 也可以是纯 Kotlin（网络层兜底）。 */
fun interface LyricParser {
    fun parse(raw: String?): Lyric

    /** 解析逐字歌词（网易云 yrc）。默认返回空：逐字是"锦上添花"，拿不到就退回行级高亮，
     * 不能因此让整首歌没有歌词。 */
    fun parseYrc(raw: String?): Lyric = Lyric.EMPTY

    /** 按格式解析逐字：YRC 先走实现方（C），空了再用纯 Kotlin 扫描器兜底；
     * QRC/KRC 直接走纯 Kotlin 扫描器。 */
    fun parseWords(raw: String?, format: WordLyricFormat?): Lyric = when (format) {
        null -> Lyric.EMPTY
        WordLyricFormat.YRC -> parseYrc(raw).takeIf { it.lines.isNotEmpty() }
            ?: WordLyricParser.parse(raw, format)
        else -> WordLyricParser.parse(raw, format)
    }
}
