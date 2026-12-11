package com.yieyu.feature.player

import com.yieyu.core.mvi.Reducer

internal object MiniPlayerReducer : Reducer<MiniPlayerUiState, MiniPlayerIntent> {

    override fun reduce(current: MiniPlayerUiState, intent: MiniPlayerIntent): MiniPlayerUiState =
        when (intent) {
            is MiniPlayerIntent.PlaybackUpdated -> current.copy(
                song = intent.playback.currentSong,
                isPlaying = intent.playback.isPlaying,
                playWhenReady = intent.playback.playWhenReady,
                isBuffering = intent.playback.isBuffering,
                hasNext = intent.playback.hasNext,
                hasPrevious = intent.playback.hasPrevious,
                durationMs = intent.playback.durationMs,
                speed = intent.playback.speed,
                error = intent.playback.error,
                actualSource = intent.playback.actualSource,
            )

            MiniPlayerIntent.TogglePlay -> current
            MiniPlayerIntent.Next -> current
            MiniPlayerIntent.Previous -> current
            MiniPlayerIntent.Retry -> current.copy(error = null, isBuffering = true)
        }
}
