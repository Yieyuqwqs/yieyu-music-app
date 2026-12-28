package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.collect

/** 「更多」层级：第一层只列板块，点板块进小板块（有返回上一层） */
internal enum class MoreSection(val title: String) {
    ROOT("更多"),
    PLAYBACK("播放"),
    AUDIO("音效"),
    SONG("歌曲"),
    DISPLAY("显示"),
}

