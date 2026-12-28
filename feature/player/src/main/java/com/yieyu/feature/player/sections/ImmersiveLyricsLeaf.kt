package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.ui.ImmersiveLyrics
import com.yieyu.core.ui.LyricLineUi
import com.yieyu.core.ui.LyricWordUi
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.PlayerIntent

/** 沉浸歌词叶子：读单一时钟，换行/逐字才重组对应行，整页不动 */
@Composable
internal fun ImmersiveLyricsLeaf(
    lyric: Lyric,
    artist: String,
    positionState: androidx.compose.runtime.State<Long>,
    onIntent: (PlayerIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val lines = remember(lyric) {
        lyric.lines.map { line ->
            LyricLineUi(
                timeMs = line.timeMs,
                text = line.text,
                translation = line.translation,
                roma = line.roma,
                words = line.words.map { LyricWordUi(it.text, it.startMs, it.durationMs) },
            )
        }
    }
    ImmersiveLyrics(
        lines = lines,
        positionState = positionState,
        modifier = modifier,
        onLineClick = { onIntent(PlayerIntent.SeekCommit(it)) },
        onDoubleTapToggle = { onIntent(PlayerIntent.TogglePlay) },
        artist = artist,
    )
}

