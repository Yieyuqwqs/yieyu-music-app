package com.yieyu.feature.player

import com.yieyu.core.mvi.Reducer

internal object QueueReducer : Reducer<QueueUiState, QueueIntent> {

    override fun reduce(current: QueueUiState, intent: QueueIntent): QueueUiState = when (intent) {
        is QueueIntent.PlaybackUpdated -> current.copy(
            queue = intent.playback.queue,
            currentIndex = intent.playback.index,
            isPlaying = intent.playback.isPlaying,
            playMode = intent.playback.playMode,
        )

        is QueueIntent.SongClicked -> current
        QueueIntent.CyclePlayMode -> current
    }
}
