package com.yieyu.feature.player.sections

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.PlayerIntent
import com.yieyu.feature.player.PlayerLayoutMetrics
import com.yieyu.feature.player.PlayerLayoutSpec
import com.yieyu.feature.player.PlayerUiState

/** 封面模式底部控制：随分页进度淡出，翻页后高度收缩让歌词区长高 */
@Composable
internal fun CoverBottomControls(
    layout: PlayerLayoutMetrics,
    visible: Boolean,
    showLyrics: Boolean,
    pageOffset: androidx.compose.runtime.State<Float>,
    pageWidthPx: androidx.compose.runtime.State<Int>,
    state: PlayerUiState,
    positionState: androidx.compose.runtime.State<Long>,
    waveformFlow: StateFlow<com.yieyu.core.player.WaveformState>,
    onIntent: (PlayerIntent) -> Unit,
    onOpenQueue: () -> Unit,
    onVolume: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onMore: () -> Unit,
) {
    val song = state.song
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220)) + expandVertically(tween(240)),
        exit = fadeOut(tween(180)) + shrinkVertically(tween(240)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    val width = pageWidthPx.value
                        .toFloat().coerceAtLeast(1f)
                    val progress =
                        (abs(pageOffset.value) / width)
                            .coerceIn(0f, 1f)
                    alpha = 1f - progress *
                        (showLyrics.compareTo(false) xor 1)
                },
        ) {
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
            )
            MainControlRow(
                song = state.song,
                hasMedia = state.hasMedia,
                hasNext = state.hasNext,
                hasPrevious = state.hasPrevious,
                isBuffering = state.isBuffering,
                isFavorite = state.isFavorite,
                playWhenReady = state.playWhenReady,
                onIntent = onIntent,
                onOpenQueue = onOpenQueue,
            )
            SecondaryControlRow(
                actualQuality = state.actualQuality,
                quality = state.quality,
                isQualitySwitching = state.isQualitySwitching,
                hasMedia = state.hasMedia,
                playMode = state.playMode,
                onQuality = { onIntent(PlayerIntent.ToggleTuning) },
                onVolume = onVolume,
                onAddToPlaylist = onAddToPlaylist,
                onDownload = {
                    onIntent(PlayerIntent.DownloadCurrent(song))
                },
                onCyclePlayMode = { onIntent(PlayerIntent.CyclePlayMode) },
                onMore = onMore,
            )
            Spacer(Modifier.height(PlayerLayoutSpec.BOTTOM_GAP_DP.dp))
        }
    }
}

