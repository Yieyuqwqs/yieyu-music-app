package com.yieyu.feature.player.sections

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.PlayerIntent
import com.yieyu.feature.player.PlayerLayoutMetrics
import com.yieyu.feature.player.PlayerUiState

/** 歌词模式底部控制：overlay 定位由调用处 modifier 决定，显隐不挤歌词 */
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

