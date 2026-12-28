package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.layout.layout
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.player.PlayMode
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.components.SecondaryButton
import com.yieyu.feature.player.PlayMode

/** 次控制行：音质 / 音量 / 加入歌单 / 下载 / 循环模式 / 更多 */
@Composable
internal fun SecondaryControlRow(
    actualQuality: AudioQuality?,
    quality: AudioQuality,
    isQualitySwitching: Boolean,
    hasMedia: Boolean,
    playMode: PlayMode,
    onQuality: () -> Unit,
    onVolume: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onDownload: () -> Unit,
    onCyclePlayMode: () -> Unit,
    onMore: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SecondaryButton(
            icon = Icons.Filled.HighQuality,
            label = isQualitySwitching.takeIf { it }?.let { "切换中" }
                ?: qualityShortLabel(actualQuality ?: quality),
            contentDescription = "音质：${quality.label}，点按选择",
            onClick = onQuality,
        )
        SecondaryButton(
            icon = Icons.Filled.VolumeUp,
            label = "音量",
            contentDescription = "系统音量",
            onClick = onVolume,
        )
        SecondaryButton(
            icon = Icons.Filled.PlaylistAdd,
            label = "加歌单",
            contentDescription = "加入歌单",
            enabled = hasMedia,
            onClick = onAddToPlaylist,
        )
        SecondaryButton(
            icon = Icons.Filled.Download,
            label = "下载",
            contentDescription = "下载这首歌",
            enabled = hasMedia,
            onClick = onDownload,
        )
        SecondaryButton(
            icon = playMode.icon(),
            label = playMode.label,
            contentDescription = "播放模式：${playMode.label}，点按切换",
            tint = tokens.accent,
            onClick = onCyclePlayMode,
        )
        SecondaryButton(
            icon = Icons.Filled.MoreHoriz,
            label = "更多",
            contentDescription = "更多",
            onClick = onMore,
        )
    }
}

