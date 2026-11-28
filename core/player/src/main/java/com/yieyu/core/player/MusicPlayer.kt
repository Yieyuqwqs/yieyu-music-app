package com.yieyu.core.player

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.AudioQuality
import kotlinx.coroutines.flow.StateFlow

/** 播放模式 */
enum class PlayMode {
    LIST_LOOP,
    SINGLE_LOOP,
    SHUFFLE;

    fun next(): PlayMode = when (this) {
        LIST_LOOP -> SINGLE_LOOP
        SINGLE_LOOP -> SHUFFLE
        SHUFFLE -> LIST_LOOP
    }

    val label: String
        get() = when (this) {
            LIST_LOOP -> "列表循环"
            SINGLE_LOOP -> "单曲循环"
            SHUFFLE -> "随机播放"
        }
}

/** 播放器对外唯一状态出口，UI 只订阅它 */
data class PlaybackState(
    val currentSong: Song? = null,
    val queue: List<Song> = emptyList(),
    val index: Int = -1,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isCompleted: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playMode: PlayMode = PlayMode.LIST_LOOP,
    val quality: AudioQuality = AudioQuality.HIGH,
    val gain: Float = 1f,
    val error: String? = null,
) {
    val hasNext: Boolean get() = index in 0 until queue.lastIndex
    val hasPrevious: Boolean get() = index > 0
    val progress: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
}

/** 网络地址解析：由数据层实现，播放器本身不碰网络细节 */
/** 解析结果：直链 + 该直链需要的请求头（防 403） */
data class ResolvedSource(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
)

fun interface PlayUrlProvider {
    suspend fun resolve(song: Song, quality: AudioQuality): ResolvedSource
}

/** 只负责播放网络 URL 流的抽象 */
interface MusicPlayer {
    val state: StateFlow<PlaybackState>

    /** 频谱（0..1 归一化），由 JNI/C++ 抽头实时产出 */
    val spectrum: StateFlow<FloatArray>

    fun setQueue(songs: List<Song>, startIndex: Int = 0)

    fun play(song: Song, queue: List<Song> = listOf(song))

    /** 队列里直接跳到某一首（队列页点击） */
    fun playAt(index: Int)

    fun setPlayMode(mode: PlayMode)
    /** 音质档位，改变后当前曲目会按新档位重新取地址 */
    fun setQuality(quality: AudioQuality)

    fun pause()

    fun resume()

    fun toggle()

    fun next()

    fun previous()

    fun seekTo(positionMs: Long)

    /** 主增益（1.0 = 原样），在 C 层做增益与限幅 */
    fun setGain(gain: Float)

    fun stop()

    fun release()
}
