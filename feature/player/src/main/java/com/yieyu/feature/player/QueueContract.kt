package com.yieyu.feature.player

import com.yieyu.core.domain.model.Song
import com.yieyu.core.mvi.MviEffect
import com.yieyu.core.mvi.MviIntent
import com.yieyu.core.mvi.UiState
import com.yieyu.core.player.PlayMode
import com.yieyu.core.player.PlaybackState

data class QueueUiState(
    val queue: List<Song> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val playWhenReady: Boolean = false,
    val isBuffering: Boolean = false,
    val playMode: PlayMode = PlayMode.LIST_LOOP,
) : UiState {
    val hasQueue: Boolean get() = queue.isNotEmpty()
}

sealed interface QueueIntent : MviIntent {
    data class PlaybackUpdated(val playback: PlaybackState) : QueueIntent
    data class SongClicked(val index: Int) : QueueIntent
    data object CyclePlayMode : QueueIntent
    data class Remove(val index: Int) : QueueIntent
    data class Move(val from: Int, val to: Int) : QueueIntent
    /** 清空队列但保留当前曲 */
    data object ClearQueue : QueueIntent
}

/** 队列页没有一次性副作用 */
sealed interface QueueEffect : MviEffect
