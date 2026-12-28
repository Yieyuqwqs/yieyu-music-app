package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.height
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.Lyric
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.LyricWindow
import com.yieyu.feature.player.PlayerIntent

/** 歌词窗叶子：同上，读单一时钟 */
@Composable
internal fun LyricWindowLeaf(
    lyric: Lyric,
    artist: String,
    positionState: androidx.compose.runtime.State<Long>,
    onIntent: (PlayerIntent) -> Unit,
    height: Dp = 132.dp,
) {
    LyricWindow(
        lyric = lyric,
        positionState = positionState,
        height = height,
        onLineClick = { onIntent(PlayerIntent.SeekCommit(it)) },
        onDoubleTapToggle = { onIntent(PlayerIntent.TogglePlay) },
        artist = artist,
    )
}

