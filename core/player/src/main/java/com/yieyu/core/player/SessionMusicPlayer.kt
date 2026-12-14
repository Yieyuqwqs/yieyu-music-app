package com.yieyu.core.player

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongAudioFeatures
import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.domain.repository.CarLyricMode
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
 * - **controller 只负责维持连接**（通知链的前提），传输动作统一走引擎：
 *   经 controller 发命令会绕过引擎的 persist/重播阈值/空队列重建/清盘等语义，
 *   同一动作连上与没连上结果不同（stop 不清队列、previous 不重播本首、
 *   暂停位置不落盘）。引擎与会话共享同一 ExoPlayer 实例，状态天然一致；
 *   外部遥控（耳机键/车机）仍经会话直达同一播放器。
 * - **队列构建、地址解析、音质档位、音效参数（EQ/混响/味精/升频/头追）** → 仍在
 *   [ExoMusicPlayer] 进程内直连。这些不是 media3 的状态，而是本地音频引擎的参数；
 *   会话与引擎在同一进程、同一个播放器实例上，因此界面看到的队列/进度与控制器一致。
 * - 会话连不上时不抛异常：断开回调主动重连自愈，传输动作走引擎不受影响。
 */
@Singleton
class SessionMusicPlayer @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val engine: ExoMusicPlayer,
) : MusicPlayer {

    @Volatile
    private var controller: MediaController? = null

    private val connectLock = Any()
    private var connecting = false

    /** 连接代次：release 后在飞的 future 完成时不能把 controller 装回去复活 */
    @Volatile
    private var connectGen = 0L

    /** 已 release：断开回调不得再重连复活（旧实现 release 后 onDisconnected 立刻重连） */
    @Volatile
    private var released = false

    private val reconnectHandler = Handler(Looper.getMainLooper())

    /** 连续断开的重连退避（毫秒）：会话反复断开时不许紧循环 bind/unbind 抢主线程 */
    private var reconnectBackoffMs = RECONNECT_BASE_MS

    private val reconnectTask = Runnable { connect() }

    /** 在飞连接的超时任务：future 永不完成时 connecting 不能永久卡死 */
    private var connectTimeoutTask: Runnable? = null

    init {
        connect()
    }

    /**
     * 往会话上连一个控制器；失败不抛，断开后可重连自愈。
     *
     * 桥接防打架三条（2026-12-12 卡转圈排查）：
     * 1. release 后绝不重连——旧实现 release 触发 onDisconnected 又立刻
     *    connect()，释放等于没释放，服务被反复拉起；
     * 2. 自动重连只在有播放意图时：暂停态服务被划掉/回收后立刻 bind
     *    会把 PlaybackService 复活，与 onTaskRemoved 的 stopSelf 对着干，
     *    bind/unbind 循环 churn 主线程与通知链。用户下一次传输动作
     *    （transport/setQueue/play 显式 connect）自然重连；
     * 3. 重连指数退避（1s→30s 封顶，连上清零）：会话因故反复断开
     *    （如 metadata 过大 Binder 事务失败）时不紧循环。
     */
    private fun connect() {
        if (released) return
        val gen: Long
        val stale: MediaController?
        synchronized(connectLock) {
            val current = controller
            if (current != null && current.isConnected) return
            if (connecting) return
            // 已断开的陈旧 controller 先摘掉释放：不摘就泄漏一条
            // bind，它的迟到 onDisconnected 还会误排重连、涨退避
            stale = current
            controller = null
            connecting = true
            gen = connectGen
        }
        stale?.release()
        val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
        val future = runCatching {
            MediaController.Builder(appContext, token)
                .setListener(object : MediaController.Listener {
                    override fun onDisconnected(controller: MediaController) {
                        val wasCurrent = synchronized(connectLock) {
                            val was = this@SessionMusicPlayer.controller === controller
                            if (was) this@SessionMusicPlayer.controller = null
                            was
                        }
                        // 陈旧连接的断开与当前连接无关，不排重连不涨退避
                        if (wasCurrent) scheduleReconnect()
                    }
                })
                .buildAsync()
        }.getOrElse {
            // buildAsync 同步抛错：connecting 必须复位，
            // 否则此后所有 connect() 都被挡死、通知链永久断
            synchronized(connectLock) { connecting = false }
            scheduleReconnect()
            return
        }
        // 连接超时自愈：服务被杀/会话为空时 future 可能永不完成，
        // connecting 卡死等于桥接永久断。超时作废这一代、排重连，
        // 迟到的 future 完成时按 gen 守卫释放，不装回去。
        val timeoutTask = Runnable {
            val timedOut = synchronized(connectLock) {
                val hit = connecting && gen == connectGen && !released
                if (hit) {
                    connectGen++
                    connecting = false
                }
                hit
            }
            if (timedOut) scheduleReconnect()
        }
        connectTimeoutTask = timeoutTask
        reconnectHandler.postDelayed(timeoutTask, CONNECT_TIMEOUT_MS)
        future.addListener(
            {
                reconnectHandler.removeCallbacks(timeoutTask)
                val connected = runCatching { future.get() }.getOrNull()
                var usable = false
                synchronized(connectLock) {
                    if (gen != connectGen || released) {
                        // 已 release/超时作废：释放刚连上的，不复活
                        connected?.release()
                        return@addListener
                    }
                    connecting = false
                    // 完成瞬间已断开（onDisconnected 先到、身份对不上
                    // 没排重连）：不装陈旧连接，走重连自愈
                    usable = connected?.isConnected == true
                    controller = if (usable) connected else null
                    if (usable) reconnectBackoffMs = RECONNECT_BASE_MS
                }
                if (!usable) {
                    connected?.release()
                    scheduleReconnect()
                }
            },
            ContextCompat.getMainExecutor(appContext),
        )
    }

    /** 断开后的自动重连：有播放意图才排，退避防紧循环（见 [connect] 说明） */
    private fun scheduleReconnect() {
        if (released) return
        val state = engine.state.value
        if (!state.playWhenReady && !state.isPlaying && !state.isBuffering) return
        reconnectHandler.removeCallbacks(reconnectTask)
        reconnectHandler.postDelayed(reconnectTask, reconnectBackoffMs)
        reconnectBackoffMs = (reconnectBackoffMs * 2).coerceAtMost(RECONNECT_MAX_MS)
    }

    /**
     * 传输动作统一走引擎，controller 只维持连接保通知链。
     * 每次动作前确保连接在（断开则重连），但动作本身不经 controller，
     * 保证连上/没连上语义完全一致。
     */
    private inline fun transport(action: () -> Unit) {
        connect()
        action()
    }

    override val state: StateFlow<PlaybackState> get() = engine.state

    override val positionMs: StateFlow<Long> get() = engine.positionMs

    override val waveform: StateFlow<WaveformState> get() = engine.waveform

    override val spectrum: StateFlow<FloatArray> get() = engine.spectrum

    override val beatPulse: StateFlow<Float> get() = engine.beatPulse

    override val headYawDegrees: StateFlow<Float> get() = engine.headYawDegrees

    override suspend fun audioFeaturesSnapshot(): Map<String, SongAudioFeatures> =
        engine.audioFeaturesSnapshot()

    // ---------- 传输：统一走引擎（controller 只保连接） ----------

    override fun pause() = transport { engine.pause() }

    override fun resume() = transport { engine.resume() }

    override fun toggle() = transport { engine.toggle() }

    override fun seekTo(positionMs: Long) = transport { engine.seekTo(positionMs) }

    override fun next() = transport { engine.next() }

    override fun previous() = transport { engine.previous() }

    override fun playAt(index: Int) = transport { engine.playAt(index) }

    override fun playNext(song: Song) = transport { engine.playNext(song) }

    override fun enqueue(song: Song) = transport { engine.enqueue(song) }

    override fun removeFromQueue(index: Int) = transport { engine.removeFromQueue(index) }

    override fun moveInQueue(from: Int, to: Int) = transport { engine.moveInQueue(from, to) }

    override fun clearQueue() = transport { engine.clearQueue() }

    override fun retryCurrent() = transport { engine.retryCurrent() }

    override fun replaceCurrent(song: Song) = transport { engine.replaceCurrent(song) }

    override fun stop() = transport { engine.stop() }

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

    override fun setEq(
        enabled: Boolean,
        gainsDb: FloatArray,
        presetName: String?,
        customName: String?,
        persist: Boolean,
    ) = engine.setEq(enabled, gainsDb, presetName, customName, persist)

    override fun setSurround(mode: Int, amount: Float, speedHz: Float) =
        engine.setSurround(mode, amount, speedHz)

    override fun setReverb(preset: Int, wet: Float, irWav: ByteArray?) = engine.setReverb(preset, wet, irWav)

    override fun setReverbMix(dry: Float, wetGain: Float) = engine.setReverbMix(dry, wetGain)

    override fun setReverbWet(wet: Float) = engine.setReverbWet(wet)

    override fun setCustomIr(
        kind: Int,
        synthId: String?,
        importedId: String?,
    ): Boolean = engine.setCustomIr(kind, synthId, importedId)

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

    // ---------- 播放类功能：引擎侧参数（与音效同理，不是 media3 状态） ----------

    override fun setSpeed(speed: Float) = engine.setSpeed(speed)

    override fun setSpeedTransient(speed: Float) = engine.setSpeedTransient(speed)

    override fun setPitchSemitones(semitones: Int) = engine.setPitchSemitones(semitones)

    override fun setCrossfadeMs(ms: Int) = engine.setCrossfadeMs(ms)

    override fun setGaplessEnabled(enabled: Boolean) = engine.setGaplessEnabled(enabled)

    override fun setLoudness(enabled: Boolean, targetDb: Float) =
        engine.setLoudness(enabled, targetDb)

    override fun setVocal(mode: Int, strength: Float) =
        engine.setVocal(mode, strength)

    override fun setHeadphoneEq(enabled: Boolean, profile: Int, strength: Float) =
        engine.setHeadphoneEq(enabled, profile, strength)

    override fun setCrossfeed(strength: Float) =
        engine.setCrossfeed(strength)

    override fun setOrbit8d(enabled: Boolean, speedHz: Float, strength: Float) =
        engine.setOrbit8d(enabled, speedHz, strength)

    override fun analyzerSnapshot() = engine.analyzerSnapshot()

    override fun setSpatialPlacement(
        enabled: Boolean,
        x: Float,
        y: Float,
        persist: Boolean,
    ) = engine.setSpatialPlacement(enabled, x, y, persist)

    override fun setHeadTracking(enabled: Boolean, sensitivity: Float): Boolean =
        engine.setHeadTracking(enabled, sensitivity)

    override fun calibrateHeadTracking() = engine.calibrateHeadTracking()

    override fun setPersonalHrtf(
        enabled: Boolean,
        abPersonal: Boolean,
        headCircumferenceCm: Float,
        earHeightMm: Float,
        earWidthMm: Float,
        persist: Boolean,
    ) = engine.setPersonalHrtf(
        enabled, abPersonal, headCircumferenceCm, earHeightMm, earWidthMm, persist,
    )

    override fun setRestore(
        declipEnabled: Boolean,
        declipStrength: Float,
        denoiseEnabled: Boolean,
        denoiseStrength: Float,
    ) = engine.setRestore(
        declipEnabled, declipStrength, denoiseEnabled, denoiseStrength,
    )

    override fun setMultiband(
        enabled: Boolean,
        preset: Int,
        gainDb: List<Float>,
        thresholdDb: List<Float>,
        ratio: List<Float>,
        exciter: Float,
    ) = engine.setMultiband(enabled, preset, gainDb, thresholdDb, ratio, exciter)

    override fun setExpander(
        enabled: Boolean,
        mode: Int,
        thresholdDb: Float,
        ratio: Float,
        attackMs: Float,
        releaseMs: Float,
    ) = engine.setExpander(
        enabled, mode, thresholdDb, ratio, attackMs, releaseMs,
    )

    override fun setRoomEq(
        enabled: Boolean,
        profileName: String?,
        gainsDb: List<Float>,
        strength: Float,
    ) = engine.setRoomEq(enabled, profileName, gainsDb, strength)

    override fun setHqStretch(enabled: Boolean) =
        engine.setHqStretch(enabled)

    override fun setSilenceTrim(enabled: Boolean) =
        engine.setSilenceTrim(enabled)

    override fun setHearingCap(enabled: Boolean, capDb: Float) =
        engine.setHearingCap(enabled, capDb)

    override fun setCarLyricMode(mode: CarLyricMode) = engine.setCarLyricMode(mode)

    override fun setCarLyricLine(line: String?, songKey: String?) =
        engine.setCarLyricLine(line, songKey)

    override fun setIslandLyric(json: String?, songKey: String?) =
        engine.setIslandLyric(json, songKey)

    override fun setAudioFocusBehavior(behavior: AudioFocusBehavior, pauseOnNoisy: Boolean) =
        engine.setAudioFocusBehavior(behavior, pauseOnNoisy)

    override fun setDataSaver(enabled: Boolean, quality: AudioQuality) =
        engine.setDataSaver(enabled, quality)

    override fun setSleepTimer(minutes: Int?, stopAfterCurrent: Boolean) =
        engine.setSleepTimer(minutes, stopAfterCurrent)

    override fun cancelSleepTimer() = engine.cancelSleepTimer()

    override fun setAlarmFadeFactor(factor: Float) = engine.setAlarmFadeFactor(factor)

    override fun setAbLoopA() = engine.setAbLoopA()

    override fun setAbLoopB() = engine.setAbLoopB()

    override fun clearAbLoop() = engine.clearAbLoop()

    override fun setChannelBalance(
        balance: Float,
        monoMode: com.yieyu.core.domain.model.MonoMode,
    ) = engine.setChannelBalance(balance, monoMode)

    override fun setPodcastMode(enabled: Boolean, skipSilence: Boolean) =
        engine.setPodcastMode(enabled, skipSilence)

    override fun addPodcastBookmark(note: String): Boolean =
        engine.addPodcastBookmark(note)

    override fun removePodcastBookmark(positionMs: Long) =
        engine.removePodcastBookmark(positionMs)

    override fun addPodcastChapter(title: String): Boolean =
        engine.addPodcastChapter(title)

    override fun removePodcastChapter(startMs: Long) =
        engine.removePodcastChapter(startMs)

    override fun seekToChapter(startMs: Long) = engine.seekToChapter(startMs)

    override suspend fun renderReversed(
        song: com.yieyu.core.domain.model.Song,
        onProgress: (Float) -> Unit,
    ): com.yieyu.core.domain.model.Song = engine.renderReversed(song, onProgress)

    override fun setUsbBitPerfect(enabled: Boolean) = engine.setUsbBitPerfect(enabled)

    override fun setDopEnabled(enabled: Boolean) = engine.setDopEnabled(enabled)

    override fun playAtPosition(
        song: com.yieyu.core.domain.model.Song,
        queue: List<com.yieyu.core.domain.model.Song>,
        startPositionMs: Long,
    ) = engine.playAtPosition(song, queue, startPositionMs)

    /** 只释放控制器的连接，播放器归服务所有（服务活着歌就能继续播） */
    override fun release() {
        // 先置 released 再释放：controller.release() 触发的
        // onDisconnected 看到它就不会排重连（旧实现会立刻复活）
        released = true
        reconnectHandler.removeCallbacks(reconnectTask)
        connectTimeoutTask?.let { reconnectHandler.removeCallbacks(it) }
        connectTimeoutTask = null
        val toRelease: MediaController?
        synchronized(connectLock) {
            connectGen++
            connecting = false
            toRelease = controller
            controller = null
        }
        toRelease?.release()
    }

    private companion object {
        const val RECONNECT_BASE_MS = 1_000L
        const val RECONNECT_MAX_MS = 30_000L

        /** 连接超时：正常 bind 远快于此，超时即作废重连（见 connect） */
        const val CONNECT_TIMEOUT_MS = 10_000L
    }
}
