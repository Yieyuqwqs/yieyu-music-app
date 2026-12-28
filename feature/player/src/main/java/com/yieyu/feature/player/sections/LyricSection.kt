package com.yieyu.feature.player.sections

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.ui.ImmersiveLyrics
import com.yieyu.core.ui.LyricLineUi
import com.yieyu.core.ui.LyricWordUi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect

@Composable
internal fun LyricsBottomControls(
    layout: PlayerLayoutMetrics,
    visible: Boolean,
    state: PlayerUiState,
    positionState: androidx.compose.runtime.State<Long>,
    waveformFlow: StateFlow<com.yieyu.core.player.WaveformState>,
    onIntent: (PlayerIntent) -> Unit,
    onOpenQueue: () -> Unit,
    onWakeControls: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220)) +
            slideInVertically(tween(220)) { it / 2 },
        exit = fadeOut(tween(180)) +
            slideOutVertically(tween(180)) { it / 2 },
        modifier = modifier,
    ) {
        Column {
            StatusSlot(
                error = state.error,
                lyricFailed = state.lyricFailed,
                speed = state.speed,
                pitchSemitones = state.pitchSemitones,
                sleepAfterCurrent = state.sleepAfterCurrent,
                sleepRemainingMs = state.sleepRemainingMs,
                abLoopA = state.abLoopA,
                abLoopB = state.abLoopB,
                onIntent = onIntent,
                reservedHeight = layout.statusSlotHeightDp.dp,
            )
            ProgressSection(
                durationMs = state.durationMs,
                songKey = state.song?.let { "${it.source.name}|${it.id}" },
                hasMedia = state.hasMedia,
                positionState = positionState,
                waveformFlow = waveformFlow,
                onIntent = onIntent,
                onInteraction = { onWakeControls() },
            )
            MainControlRow(
                song = state.song,
                hasMedia = state.hasMedia,
                hasNext = state.hasNext,
                hasPrevious = state.hasPrevious,
                isBuffering = state.isBuffering,
                isFavorite = state.isFavorite,
                playWhenReady = state.playWhenReady,
                onIntent = { intent ->
                    onWakeControls()
                    onIntent(intent)
                },
                onOpenQueue = onOpenQueue,
            )
        }
    }
}

/** 面板与对话框（独立窗口，不占播放页布局）；开关状态见 [PlayerOverlayState] */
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

/** 细进度条区：强调色细轨 + 两端时间（对齐参考截图）。拖动本地状态不被时钟回弹，松手才 seek；
 * [onInteraction] 供歌词模式续命控制区。 */
