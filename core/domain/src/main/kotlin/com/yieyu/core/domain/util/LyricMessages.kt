package com.yieyu.core.domain.util

/**
 * 歌词相关的用户可见文案。
 *
 * 播放页（feature/player）弹提示、桌面歌词（app）显示占位行，说的是同一件事，
 * 放 domain 只有一份，改文案不用两处对齐。
 */
object LyricMessages {

    /** 歌词拉取失败时给用户看的人话 */
    const val LOAD_FAILED = "歌词加载失败"
}
