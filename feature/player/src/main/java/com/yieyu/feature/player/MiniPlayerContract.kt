package com.yieyu.feature.player

import com.yieyu.core.domain.model.Song
import com.yieyu.core.mvi.MviEffect
import com.yieyu.core.mvi.MviIntent
import com.yieyu.core.mvi.UiState
import com.yieyu.core.player.PlaybackState

data class MiniPlayerUiState(
    val song: Song? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val hasNext: Boolean = false,
    val progress: Float = 0f,
) : UiState

sealed interface MiniPlayerIntent : MviIntent {
    data object TogglePlay : MiniPlayerIntent
    data object Next : MiniPlayerIntent
    data object Previous : MiniPlayerIntent
    data class PlaybackUpdated(val playback: PlaybackState) : MiniPlayerIntent
}

/** 迷你播放条没有一次性副作用 */
sealed interface MiniPlayerEffect : MviEffect
