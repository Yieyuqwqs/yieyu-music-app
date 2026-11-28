package com.yieyu.feature.player

import com.yieyu.core.mvi.Reducer

internal object MiniPlayerReducer : Reducer<MiniPlayerUiState, MiniPlayerIntent> {

    override fun reduce(current: MiniPlayerUiState, intent: MiniPlayerIntent): MiniPlayerUiState =
        when (intent) {
            is MiniPlayerIntent.PlaybackUpdated -> current.copy(
                song = intent.playback.currentSong,
                isPlaying = intent.playback.isPlaying,
                isBuffering = intent.playback.isBuffering,
                hasNext = intent.playback.hasNext,
                progress = intent.playback.progress,
            )

            MiniPlayerIntent.TogglePlay -> current
            MiniPlayerIntent.Next -> current
            MiniPlayerIntent.Previous -> current
        }
}
