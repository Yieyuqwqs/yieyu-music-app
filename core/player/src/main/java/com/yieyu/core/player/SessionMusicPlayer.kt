package com.yieyu.core.player

import android.content.ComponentName
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.player.service.NotificationProbe
import com.yieyu.core.player.service.PlaybackService
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.StateFlow

/**
 * UI 唯一的播放器入口（2026-12-02 架构整改）。
 *
 * ## 为什么要有这个类
 *
 * media3 的通知链有硬性前提（`MediaSessionService.onGetSession` 的约定）：
 * **只有某个 [MediaController] 用本服务的 SessionToken 连进来，服务才会把这个会话**
 * **纳入管理；纳入管理才有内部通知控制器，才有 updateNotification。**
 *
 * 整改前 UI 直接操作 Hilt 单例 [ExoMusicPlayer]，从来没有任何 controller 连进来，
 * 于是"歌在放、通知栏什么都没有"。上一版在服务里自己连了一个假 controller 强行接管，
 * 那只是把症状盖住：UI 与用户动作仍然绕开会话，遥控（耳机键/车机/手表）永远接不上。
 *
 * ## 现在的分工
 *
 * - **用户传输动作**（播放/暂停/切歌/seek/停止）→ 一律经 [controller] 走会话。
 *   UI 不再是"直接拨播放器"，而是像车机一样是会话的一个客户端。
 * - **队列构建、地址解析、音质档位、音效参数（EQ/混响/味精/升频/头追）** → 仍在
 *   [ExoMusicPlayer] 进程内直连。这些不是 media3 的状态，而是本地音频引擎的参数；
 *   会话与引擎在同一进程、同一个播放器实例上，因此界面看到的队列/进度与控制器一致。
 * - 会话连不上时**不静默**：[NotificationProbe] 会记下错误，自检行的 `ctl=` 直接暴露。
 */
@Singleton
class SessionMusicPlayer @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val engine: ExoMusicPlayer,
) : MusicPlayer {

    @Volatile
    private var controller: MediaController? = null

    @Volatile
    private var connecting = false

    init {
        connect()
    }

    /** 往会话上连一个控制器；失败不抛，交给自检行显示 */
    private fun connect() {
        if (controller != null || connecting) return
        connecting = true
        val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
        val future = MediaController.Builder(appContext, token).buildAsync()
        future.addListener(
            {
                connecting = false
                val connected = runCatching { future.get() }.getOrNull()
                controller = connected
                if (connected == null) {
                    NotificationProbe.noteControllers(0)
                } else {
                    // 服务 onConnect 也会记一次；这里先记，便于服务还没起来时也有读数
                    NotificationProbe.noteControllers(1)
                }
            },
            ContextCompat.getMainExecutor(appContext),
        )
    }

    /**
     * 传输动作统一出口。
     *
     * 连不上会话时才回落到引擎直连——这是**应急通道**，不是常态：
     * 一旦走到这里，自检行 `ctl=0` 会立刻显示出来，不会被悄悄掩盖。
     */
    private inline fun transport(
        onController: (MediaController) -> Unit,
        onFallback: () -> Unit,
    ) {
        val current = controller
        if (current == null) {
            connect()
            onFallback()
            return
        }
        runCatching { onController(current) }.onFailure { error ->
            NotificationProbe.noteError(error)
            onFallback()
        }
    }

    override val state: StateFlow<PlaybackState> get() = engine.state

    override val spectrum: StateFlow<FloatArray> get() = engine.spectrum

    // ---------- 传输：走会话 ----------

    override fun pause() = transport({ it.pause() }, { engine.pause() })

    override fun resume() = transport({ it.play() }, { engine.resume() })

    override fun toggle() = transport({ if (it.isPlaying) it.pause() else it.play() }, { engine.toggle() })

    override fun seekTo(positionMs: Long) = transport({ it.seekTo(positionMs) }, { engine.seekTo(positionMs) })

    override fun next() = transport({ it.seekToNextMediaItem() }, { engine.next() })

    override fun previous() = transport({ it.seekToPreviousMediaItem() }, { engine.previous() })

    override fun playAt(index: Int) = transport(
        {
            it.seekToDefaultPosition(index)
            it.play()
        },
        { engine.playAt(index) },
    )

    override fun stop() = transport({ it.stop() }, { engine.stop() })

    // ---------- 队列 / 解析 / 音质：引擎侧（同一实例，与会话共享队列） ----------

    override fun setQueue(songs: List<Song>, startIndex: Int) {
        engine.setQueue(songs, startIndex)
        connect()
    }

    override fun play(song: Song, queue: List<Song>) {
        engine.play(song, queue)
        connect()
    }

    override fun setPlayMode(mode: PlayMode) = engine.setPlayMode(mode)

    override fun setQuality(quality: AudioQuality) = engine.setQuality(quality)

    // ---------- 音效参数：引擎侧（不是 media3 的状态） ----------

    override fun setGain(gain: Float) = engine.setGain(gain)

    override fun setEq(enabled: Boolean, gainsDb: FloatArray) = engine.setEq(enabled, gainsDb)

    override fun setSurround(mode: Int, amount: Float, speedHz: Float) =
        engine.setSurround(mode, amount, speedHz)

    override fun setReverb(preset: Int, wet: Float, irWav: ByteArray?) = engine.setReverb(preset, wet, irWav)

    override fun setReverbMix(dry: Float, wetGain: Float) = engine.setReverbMix(dry, wetGain)

    override val reverbIrReady: Boolean get() = engine.reverbIrReady

    override fun setHiresTarget(targetRate: Int) = engine.setHiresTarget(targetRate)

    override fun setHrtf(enabled: Boolean): Boolean = engine.setHrtf(enabled)

    override fun setHrtfListener(values: FloatArray) = engine.setHrtfListener(values)

    override fun setVinyl(
        enabled: Boolean,
        amount: Float,
        tube: Boolean,
        noise: Boolean,
        wow: Boolean,
    ) = engine.setVinyl(enabled, amount, tube, noise, wow)

    /** 只释放控制器的连接，播放器归服务所有（服务活着歌就能继续播） */
    override fun release() {
        controller?.release()
        controller = null
        NotificationProbe.noteControllers(0)
    }
}
