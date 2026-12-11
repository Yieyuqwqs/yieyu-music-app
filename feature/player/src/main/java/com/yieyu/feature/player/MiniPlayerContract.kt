package com.yieyu.feature.player

import com.yieyu.core.domain.model.Song
import com.yieyu.core.mvi.MviEffect
import com.yieyu.core.mvi.MviIntent
import com.yieyu.core.mvi.UiState
import com.yieyu.core.player.PlaybackState

data class MiniPlayerUiState(
    val song: Song? = null,
    val isPlaying: Boolean = false,
    val playWhenReady: Boolean = false,
    val isBuffering: Boolean = false,
    val hasNext: Boolean = false,
    val hasPrevious: Boolean = false,
    /** 进度线分母；逐 tick 进度走 MusicPlayer.positionMs 叶子收集，不进 UiState */
    val durationMs: Long = 0L,
    /** 倍速：进度线外推要乘它，否则 2 倍速时进度线系统性滞后 */
    val speed: Float = 1f,
    val error: String? = null,
    /** 实际在播来源；与歌曲平台不同 = 已换源，标题行如实标注 */
    val actualSource: com.yieyu.core.domain.repository.MusicPlatform? = null,
) : UiState

sealed interface MiniPlayerIntent : MviIntent {
    data object TogglePlay : MiniPlayerIntent
    data object Next : MiniPlayerIntent
    data object Previous : MiniPlayerIntent
    data object Retry : MiniPlayerIntent
    data class PlaybackUpdated(val playback: PlaybackState) : MiniPlayerIntent
}

/** 迷你播放条没有一次性副作用 */
sealed interface MiniPlayerEffect : MviEffect
