package com.yieyu.core.player

import java.io.IOException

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
    /**
     * 音频抽头自检（最近一条）。设备上没有 adb/logcat，把关键信号摆到界面上，
     * 用户读一眼就能告诉我"抽头到底有没有在收到数据"。
     */
    val audioDebug: String? = null,
    /**
     * 假无损鉴别的**人话结论**（C++ 内核实时统计）。
     *
     * 自检行里已经有紧凑的 `ll=20.1k/0.92/1`，但那是给排查用的；
     * 界面上要显示"大概率真无损 · 92 分（内容到 20.1k）"这种能读懂的话。
     * 还没攒够样本时这里给的是"还判不了（已统计 x 秒）"，绝不假装有结论。
     */
    val losslessLabel: String? = null,
) {
    val hasNext: Boolean get() = index in 0 until queue.lastIndex
    val hasPrevious: Boolean get() = index > 0
    val progress: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
}

/** 网络地址解析：由数据层实现，播放器本身不碰网络细节 */
/** 解析结果：直链 + 该直链需要的请求头（防 403）+ 过期时间（解析服务给的 _cacheTTL / expi） */
data class ResolvedSource(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val expiresAtMs: Long? = null,
    /**
     * 解析服务回了非空 ekey —— 这条直链**可能**是加密的。
     *
     * 播放器不会因此拒绝播放（那正是以前"放不了歌"的原因之一）：
     * 先照常试着播，只有在真失败时才把"可能需要解密"作为失败原因告诉用户。
     */
    val encrypted: Boolean = false,
)

/**
 * 缓存里还没有这首歌的直链时抛出。
 *
 * 用异常而不是「在 DataSource 里 runBlocking 去解析」，是因为 ExoPlayer 的 Loader 线程被阻塞后
 * 切歌/seek 都无法中断，错误也会被压成一个笼统的 IOException。
 * 现在由 [com.yieyu.core.player.ExoMusicPlayer] 捕获它，异步解析完再 prepare 重试。
 */
class UrlNotReadyException(val songId: String) : IOException("播放地址未就绪：$songId")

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

    /**
     * 设置 31 段均衡器（P2-①）。
     *
     * enabled = false 时音频链路必须逐字节透传——这条在 C 侧由 memcpy 保证，
     * 不依赖调用方谨慎。
     *
     * 默认空实现：不是所有播放器实现都支持 EQ，接口层不强制。
     */
    fun setEq(enabled: Boolean, gainsDb: FloatArray) = Unit

    /** 环绕：mode 0=关 1=声场 2=沉浸 3=旋转 */
    fun setSurround(mode: Int, amount: Float, speedHz: Float) = Unit

    /**
     * 混响：preset 0=关 1=电话 2=教室 3=大厅 4=电影院 5=卫生间。
     * @param irWav 脉冲响应 wav 字节；为 null 时用已装载的 IR（没有就回退算法混响）
     */
    fun setReverb(preset: Int, wet: Float, irWav: ByteArray? = null) = Unit

    /** 干/湿双音量：原声 0~1，效果 0~2.4（240%） */
    fun setReverbMix(dry: Float, wetGain: Float) = Unit

    /**
     * 最近一次换混响房间时，真实 IR 到底装上没有。
     * 界面显示"真实 IR / 算法内核"必须读这个值，而不是自己去猜。
     */
    val reverbIrReady: Boolean
        get() = false


    /**
     * 头追空间音频开关。
     * @return true = 真的可用；false = 这轮不可用（没链上 Steam Audio SDK）
     */
    /** 升频目标率：0 = 关，96000 / 192000 = 目标输出率 */
    fun setHiresTarget(targetRate: Int) = Unit

    fun setHrtf(enabled: Boolean): Boolean = false


    /** 头部朝向：右(3)+上(3)+前(3)，由传感器线程高频调用 */
    fun setHrtfListener(values: FloatArray) = Unit




    /**
     * 味精（模拟黑胶 / 胆机）。enabled = false 时必须完全旁路。
     */
    fun setVinyl(
        enabled: Boolean,
        amount: Float,
        tube: Boolean,
        noise: Boolean,
        wow: Boolean,
    ) = Unit

}
