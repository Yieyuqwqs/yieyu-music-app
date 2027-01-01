package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.yieyu.core.domain.model.Song
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.PlayerScreen

/** 播放页浮层开关集合：面板/对话框可以叠放（如歌单 sheet 上再叠新建歌单对话框），所以不用密封类互斥，
 * 而是独立开关收进一个持有者， PlayerScreen 本体只管页面与手势，浮层渲染见 PlayerOverlays。 */
internal class PlayerOverlayState {
    var moreSection by mutableStateOf<MoreSection?>(null)
    var playlistTarget by mutableStateOf<Song?>(null)
    var showCreatePlaylist by mutableStateOf(false)
    var showVolume by mutableStateOf(false)
    var showInfo by mutableStateOf(false)
    var showComments by mutableStateOf(false)
    var showCrossSource by mutableStateOf(false)
    var showFluidVisualizer by mutableStateOf(false)
    var showLyricPoster by mutableStateOf(false)
    var showLyricVideo by mutableStateOf(false)
    var showSongNotes by mutableStateOf(false)
    var showSongStory by mutableStateOf(false)
    var showMv by mutableStateOf(false)
}

