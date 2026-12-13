package com.yieyu.core.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import com.yieyu.core.domain.model.NoiseMixCodec
import com.yieyu.core.domain.model.NoiseMixKind
import com.yieyu.core.domain.model.NoiseMixSettings
import com.yieyu.core.domain.model.NoiseSynth
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.locks.LockSupport
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 白噪音混音：音乐播放时叠加一层本地合成底噪（白/粉/棕/雨声），
 * 独立音量，开关/种类/音量持久化，零素材文件。
 *
 * 跟随语义：只在音乐真的在播（isPlaying）时出声；音乐暂停/缓冲
 * 底噪淡出并停写（AudioTrack pause + 线程 park，不占 CPU），
 * 恢复播放淡入。不抢音频焦点——抢了会把音乐本身 duck/暂停，
 * 那就不是混音了；系统混音器负责叠加。
 *
 * 静音靠底噪自己的音量 0 / 淡出到 0，不碰主增益契约。
 * 合成在独立线程逐块写 AudioTrack（同专注噪声的做法），
 * 主线程只改目标音量，不掉帧。
 */
@Singleton
class NoiseMixController @Inject constructor(
    @ApplicationContext context: Context,
    private val player: MusicPlayer,
) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(
        NoiseMixCodec.decode(prefs.getString(KEY, null)),
    )
    val settings: StateFlow<NoiseMixSettings> = _settings.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var started = false

    /** 线程要追的目标音量（0 = 静默）；播放状态/设置变化时更新 */
    @Volatile
    private var targetGain = 0f

    @Volatile
    private var kind: NoiseMixKind = _settings.value.kind

    /** 开关关掉后线程淡出完自退出；true 表示线程应该活着 */
    @Volatile
    private var threadWanted = false

    private var thread: Thread? = null

    /** App 启动时调一次：开关关时只挂观察，不建线程不出声 */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            combine(
                _settings,
                player.state.map { it.isPlaying }.distinctUntilChanged(),
            ) { settings, playing -> settings to playing }
                .collect { (settings, playing) ->
                    kind = settings.kind
                    threadWanted = settings.enabled
                    targetGain = if (settings.enabled && playing) {
                        settings.volume
                    } else {
                        0f
                    }
                    if (settings.enabled) ensureThread()
                }
        }
    }

    @Synchronized
    fun update(transform: (NoiseMixSettings) -> NoiseMixSettings) {
        val next = transform(_settings.value).normalized()
        _settings.value = next
        prefs.edit().putString(KEY, NoiseMixCodec.encode(next)).apply()
    }

    /** 备份导出/恢复（文本格式见 [NoiseMixCodec]） */
    fun exportText(): String = NoiseMixCodec.encode(_settings.value)

    fun importText(text: String) {
        update { NoiseMixCodec.decode(text) }
    }

    @Synchronized
    private fun ensureThread() {
        if (thread?.isAlive == true) return
        thread = Thread({ runLoop() }, "noise-mix").apply {
            isDaemon = true
            start()
        }
    }

    private fun runLoop() {
        val sampleRate = 44_100
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBuffer, sampleRate))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return

        var synthKind = kind
        var synth = NoiseSynth(synthKind, SystemClock.elapsedRealtime())
        val chunk = ShortArray(1_024)
        var gain = 0f
        var playing = false
        try {
            while (threadWanted || gain > 0f) {
                val target = targetGain
                if (target <= 0f && gain <= 0f) {
                    // 音乐暂停/开关刚关但还没淡完前不会走到这：
                    // 静默期停写 park，等恢复播放再唤醒（轮询 120ms 可忽略）
                    if (playing) {
                        runCatching { track.pause() }
                        playing = false
                    }
                    if (!threadWanted) break
                    LockSupport.parkNanos(120_000_000L)
                    continue
                }
                if (!playing) {
                    runCatching { track.play() }
                    playing = true
                }
                if (kind != synthKind) {
                    synthKind = kind
                    synth = NoiseSynth(synthKind, SystemClock.elapsedRealtime())
                }
                // 约 0.8 秒淡入/淡出，防爆音也防开关突兀
                val step = 1f / (sampleRate * 0.8f)
                for (i in chunk.indices) {
                    gain = when {
                        gain < target -> minOf(target, gain + step)
                        gain > target -> maxOf(target, gain - step)
                        else -> gain
                    }
                    chunk[i] = (synth.nextSample() * gain * Short.MAX_VALUE)
                        .roundToInt()
                        .coerceIn(-32_768, 32_767)
                        .toShort()
                }
                val written = runCatching {
                    track.write(chunk, 0, chunk.size)
                }.getOrDefault(-1)
                if (written < 0) break
            }
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
            synchronized(this) {
                if (thread === Thread.currentThread()) {
                    thread = null
                    // 退出竞态复查：淡出/静默退出途中用户重新打开时，
                    // ensureThread 看到本线程还活着会直接返回；
                    // 不在这里补拉新线程，底噪就静默死到下次状态变化
                    if (threadWanted) ensureThread()
                }
            }
        }
    }

    private companion object {
        const val PREFS = "noise_mix"
        const val KEY = "settings_v1"
    }
}
