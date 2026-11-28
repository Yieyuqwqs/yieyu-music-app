package com.yieyu.core.domain.lyric

import com.yieyu.core.domain.model.Lyric

/**
 * 歌词解析端口。
 * 实现可以是 C（JNI，见 :core:native），也可以是纯 Kotlin（网络层兜底）。
 */
fun interface LyricParser {
    fun parse(raw: String?): Lyric
}
