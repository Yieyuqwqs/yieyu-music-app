package com.yieyu.feature.player

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.Song
import com.yieyu.core.mvi.MviEffect
import com.yieyu.core.mvi.MviIntent
import com.yieyu.core.mvi.UiState
import com.yieyu.core.player.PlayMode
import com.yieyu.core.player.PlaybackState

/** 播放页唯一状态源 */
data class PlayerUiState(
    val song: Song? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val hasNext: Boolean = false,
    val hasPrevious: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isSeeking: Boolean = false,
    val seekProgressMs: Long = 0L,
    val error: String? = null,
    /** C/C++ 抽头产出的归一化频谱（0..1） */
    @Suppress("ArrayInDataClass")
    val spectrum: FloatArray = FloatArray(0),
    /** 歌词（C 解析器产出，失败时由 Kotlin 兜底） */
    val lyric: Lyric = Lyric.EMPTY,
    /** 播放模式 */
    val playMode: PlayMode = PlayMode.LIST_LOOP,
    /** 音质档位 */
    val quality: AudioQuality = AudioQuality.HIGH,
    /** C 层主增益（1.0 = 原样） */
    val gain: Float = 1f,
    /** 调音面板是否展开 */
    val showTuning: Boolean = false,
    /** 是否已收藏 */
    val isFavorite: Boolean = false,
) : UiState {

    /** 拖拽中以手指位置为准，避免被播放器进度回弹 */
    val displayPositionMs: Long get() = if (isSeeking) seekProgressMs else positionMs

    val progress: Float
        get() = if (durationMs > 0L) {
            (displayPositionMs.toFloat() / durationMs).coerceIn(0f, 1f)
        } else {
            0f
        }

    val hasMedia: Boolean get() = song != null
}

sealed interface PlayerIntent : MviIntent {
    data object TogglePlay : PlayerIntent
    data object Next : PlayerIntent
    data object Previous : PlayerIntent
    data class SeekPreview(val positionMs: Long) : PlayerIntent
    data class SeekCommit(val positionMs: Long) : PlayerIntent
    data class PlaybackUpdated(val playback: PlaybackState) : PlayerIntent
    data class SpectrumUpdated(@Suppress("ArrayInDataClass") val bins: FloatArray) : PlayerIntent
    data class LyricLoaded(val lyric: Lyric) : PlayerIntent
    data object CyclePlayMode : PlayerIntent
    data object ToggleTuning : PlayerIntent
    data object ToggleFavorite : PlayerIntent
    data class FavoriteLoaded(val isFavorite: Boolean) : PlayerIntent
    data class QualityChanged(val quality: AudioQuality) : PlayerIntent
    data class GainChanged(val gain: Float) : PlayerIntent
}

sealed interface PlayerEffect : MviEffect {
    data class ShowMessage(val text: String) : PlayerEffect
}
