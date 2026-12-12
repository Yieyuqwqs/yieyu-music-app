package com.yieyu.core.player

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.yieyu.core.domain.model.DataCategory
import com.yieyu.core.domain.model.DataUsageLogic
import com.yieyu.core.domain.model.DualEarLogic
import com.yieyu.core.domain.model.DualEarNotificationLogic
import com.yieyu.core.domain.model.DualEarPlayMode
import com.yieyu.core.domain.model.DualEarQueueLogic
import com.yieyu.core.domain.repository.DataUsageRepository
import com.yieyu.core.domain.model.EarSide
import com.yieyu.core.domain.model.Song
import com.yieyu.core.player.audio.EarChannelProcessor
import com.yieyu.core.player.audio.HeaderAwareDataSources
import com.yieyu.core.player.playback.UrlResolver
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

/** 一只耳朵的播放状态 */
data class EarState(
    val song: Song? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val volume: Float = DualEarLogic.DEFAULT_VOLUME,
    val error: String? = null,
    /** 实际播放来源与原平台不同（换源）时的如实标注 */
    val sourceSwitchNote: String? = null,
    val ended: Boolean = false,
    /** 这只耳朵的队列位置（-1/0 = 无队列）；播完按 [mode] 自动下一首 */
    val queueIndex: Int = -1,
    val queueSize: Int = 0,
    val mode: DualEarPlayMode = DualEarPlayMode.LIST_LOOP,
)

data class DualEarState(
    val left: EarState = EarState(),
    val right: EarState = EarState(),
    /** 双耳模式是否已激活（任一耳有歌） */
    val active: Boolean = false,
) {
    fun ear(side: EarSide): EarState = if (side == EarSide.LEFT) left else right
}

/**
 * 双耳双歌控制器：两台独立 ExoPlayer，各挂 [EarChannelProcessor]
 * 只送一侧声道。左耳一首、右耳一首，互不干扰地播/停/调音量。
 *
 * 与主播放器的关系（根因式互斥，不打架）：
 * - 任一耳开始播 → 主播放器暂停；
 * - 主播放器被用户重新播放（任意入口）→ 双耳自动停止让路
 *   （观察主状态，不靠界面记得关）；
 * - 音频焦点由本控制器单独请求一次（两台播放器都不自管焦点，
 *   避免互相抢）；丢焦点两耳一起停，不自动续播。
 *
 * 解析走与主播放器同一条 [UrlResolver]（含跨平台换源与标注），
 * 音质跟随主播放器当前档位。每只耳朵有自己的队列与续播模式
 * （顺序/列表循环/单曲/随机，播完自动下一首）；前台通知
 * （[DualEarService]）提供左右耳各自播停/下一首——不用 MediaSession，
 * 一条会话表达不了两首歌，硬塞会让锁屏看到假状态。
 * 内存：两台播放器只在首次使用时创建，[stopAll] 后释放解码器，
 * 不常驻。
 */
@Singleton
class DualEarPlayer @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val urlResolver: UrlResolver,
    private val mainPlayer: MusicPlayer,
    private val dataUsage: DataUsageRepository,
) {
    // 拉流与主播放器同一旧口径：DefaultHttpDataSource + 跨协议
    // 重定向跟随（见 LegacyStreamingPolicy），http 直链直接播。
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(DualEarState())
    val state: StateFlow<DualEarState> = _state.asStateFlow()

    private inner class Ear(
        val side: EarSide,
        val processor: EarChannelProcessor,
        val player: ExoPlayer,
    ) {
        var resolveJob: Job? = null
        /** 代次：换歌/停止后旧解析结果作废，防串台 */
        var generation: Long = 0L
        /** 解析完成后要恢复到的进度（左右互换用）；0 = 从头 */
        var pendingSeekMs: Long = 0L
        /** 这只耳朵的队列与当前位置（播完/手动下一首的依据） */
        var queue: List<Song> = emptyList()
        var queueIndex: Int = -1
        /** 模式存外层 map：没选歌时也能预设，不为切模式创建播放器 */
        var mode: DualEarPlayMode
            get() = earModes.getValue(side)
            set(value) {
                earModes[side] = value
            }
        /** 自动续播闩锁：同一首 ENDED 重复回调只续一次 */
        var advancing: Boolean = false

        /**
         * 播放意图：解析窗口内 player 还没 playWhenReady，
         * 只看 player 状态会把「缓冲中点暂停」判成「点播放」，
         * 解析完成又无条件 play 把暂停复活。意图以这里为准。
         */
        var wantPlay: Boolean = false
    }

    private var ears: Map<EarSide, Ear>? = null
    private var tickJob: Job? = null
    private var focusRequest: AudioFocusRequest? = null
    private var watchingMain = false
    private val earModes = mutableMapOf(
        EarSide.LEFT to DualEarPlayMode.LIST_LOOP,
        EarSide.RIGHT to DualEarPlayMode.LIST_LOOP,
    )
    private var lastNotificationKey: String? = null
    private var serviceStarted = false

    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        ) {
            pauseBoth()
        }
    }

    // ------------------------------------------------------------ 对外控制

    /**
     * 给某只耳朵选歌并播放（另一耳不受影响）。
     * [pool] 是续播来源池（收藏/歌单/最近并集），整池作这只耳朵的
     * 队列、播完顺着续播；不给池则单曲成队（播完按模式停/循环）。
     */
    fun play(side: EarSide, song: Song, pool: List<Song> = emptyList()) {
        val earQueue = DualEarQueueLogic.buildQueue(pool, song)
        playEar(side, earQueue.songs, earQueue.index)
    }

    /** 手动下一首（通知/页面按钮；单曲循环下也真的换歌） */
    fun next(side: EarSide) {
        val ear = ears?.get(side) ?: return
        val next = DualEarQueueLogic.manualNextIndex(
            currentIndex = ear.queueIndex,
            queueSize = ear.queue.size,
            mode = ear.mode,
            shuffleCandidate = shuffleCandidate(ear.queue.size),
        ) ?: return
        playEar(side, ear.queue, next)
    }

    /** 切换这只耳朵的续播模式（顺序→列表循环→单曲→随机） */
    fun cycleMode(side: EarSide) {
        val mode = earModes.getValue(side).next()
        earModes[side] = mode
        updateEar(side) { it.copy(mode = mode) }
        refreshNotification()
    }

    private fun shuffleCandidate(queueSize: Int): Int =
        if (queueSize > 0) Random.nextInt(queueSize) else -1

    private fun playEar(side: EarSide, queue: List<Song>, index: Int) {
        val song = queue.getOrNull(index) ?: return
        val ear = ensureEars().getValue(side)
        ear.queue = queue
        ear.queueIndex = index
        ear.advancing = false
        ear.wantPlay = true
        mainPlayer.pause()
        requestFocus()
        watchMainPlayer()
        val generation = ++ear.generation
        ear.resolveJob?.cancel()
        updateEar(side) {
            it.copy(
                song = song,
                isBuffering = true,
                isPlaying = false,
                positionMs = 0L,
                durationMs = song.durationMs,
                error = null,
                sourceSwitchNote = null,
                ended = false,
                queueIndex = index,
                queueSize = queue.size,
                mode = ear.mode,
            )
        }
        _state.update { it.copy(active = true) }
        ear.player.stop()
        ear.resolveJob = scope.launch {
            try {
                val quality = mainPlayer.state.value.effectiveQuality
                val cached = urlResolver.resolve(song, quality)
                if (generation != ear.generation) return@launch
                ear.player.setMediaItem(
                    MediaItem.Builder().setUri(Uri.parse(cached.url)).build(),
                )
                ear.player.volume = _state.value.ear(side).volume
                ear.player.prepare()
                if (ear.pendingSeekMs > 0L) {
                    ear.player.seekTo(ear.pendingSeekMs)
                    ear.pendingSeekMs = 0L
                }
                // 解析窗口内用户暂停/焦点丢失：落地保持暂停，不复活
                if (ear.wantPlay) ear.player.play()
                updateEar(side) {
                    it.copy(sourceSwitchNote = cached.sourceSwitchNote)
                }
                refreshNotification()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation != ear.generation) return@launch
                updateEar(side) {
                    it.copy(
                        isBuffering = false,
                        isPlaying = false,
                        error = "这只耳朵没播成：${e.message ?: "解析失败"}",
                    )
                }
                refreshNotification()
            }
        }
        startTicking()
        refreshNotification()
    }

    fun toggle(side: EarSide) {
        val ear = ears?.get(side) ?: return
        if (_state.value.ear(side).song == null) return
        if (ear.wantPlay) {
            ear.wantPlay = false
            ear.player.pause()
        } else {
            ear.wantPlay = true
            mainPlayer.pause()
            requestFocus()
            if (_state.value.ear(side).ended) ear.player.seekTo(0L)
            ear.player.play()
            startTicking()
        }
        syncEar(side)
        refreshNotification()
    }

    fun pauseBoth() {
        ears?.values?.forEach {
            it.wantPlay = false
            it.player.pause()
        }
        EarSide.entries.forEach { syncEar(it) }
        refreshNotification()
    }

    fun playBoth() {
        val current = ears ?: return
        if (!_state.value.active) return
        mainPlayer.pause()
        requestFocus()
        current.values.forEach { ear ->
            if (_state.value.ear(ear.side).song != null) {
                ear.wantPlay = true
                if (_state.value.ear(ear.side).ended) ear.player.seekTo(0L)
                ear.player.play()
            }
        }
        startTicking()
        EarSide.entries.forEach { syncEar(it) }
        refreshNotification()
    }

    fun setVolume(side: EarSide, volume: Float) {
        val clamped = DualEarLogic.clampVolume(volume)
        ears?.get(side)?.player?.volume = clamped
        updateEar(side) { it.copy(volume = clamped) }
    }

    fun seekTo(side: EarSide, positionMs: Long) {
        val ear = ears?.get(side) ?: return
        ear.player.seekTo(positionMs.coerceAtLeast(0L))
        syncEar(side)
    }

    /** 左右互换：两首歌连队列/模式一起换耳朵（从各自当前进度继续） */
    fun swap() {
        val current = _state.value
        val leftSong = current.left.song
        val rightSong = current.right.song
        if (leftSong == null && rightSong == null) return
        val earsNow = ears ?: return
        val leftEar = earsNow.getValue(EarSide.LEFT)
        val rightEar = earsNow.getValue(EarSide.RIGHT)
        val leftQueue = leftEar.queue to leftEar.queueIndex
        val rightQueue = rightEar.queue to rightEar.queueIndex
        val leftMode = leftEar.mode
        val rightMode = rightEar.mode
        val leftPos = current.left.positionMs
        val rightPos = current.right.positionMs
        val leftVolume = current.left.volume
        val rightVolume = current.right.volume
        leftEar.mode = rightMode
        rightEar.mode = leftMode
        if (rightSong != null) {
            playEar(EarSide.LEFT, rightQueue.first, rightQueue.second)
        } else {
            clearEar(EarSide.LEFT)
        }
        if (leftSong != null) {
            playEar(EarSide.RIGHT, leftQueue.first, leftQueue.second)
        } else {
            clearEar(EarSide.RIGHT)
        }
        setVolume(EarSide.LEFT, leftVolume)
        setVolume(EarSide.RIGHT, rightVolume)
        // 解析是异步的：进度先记下，各自解析完成 prepare 后再 seek
        ears?.get(EarSide.LEFT)?.pendingSeekMs = rightPos
        ears?.get(EarSide.RIGHT)?.pendingSeekMs = leftPos
        refreshNotification()
    }

    /** 停掉双耳并释放两台播放器（退出模式）；主播放器不自动恢复 */
    fun stopAll() {
        ears?.values?.forEach { ear ->
            ear.generation++
            ear.resolveJob?.cancel()
            ear.player.stop()
            ear.player.clearMediaItems()
            ear.player.release()
        }
        ears = null
        tickJob?.cancel()
        tickJob = null
        abandonFocus()
        _state.value = DualEarState(
            left = EarState(
                volume = _state.value.left.volume,
                mode = _state.value.left.mode,
            ),
            right = EarState(
                volume = _state.value.right.volume,
                mode = _state.value.right.mode,
            ),
        )
        // 退出双耳：前台服务与通知一并清除，不留幽灵通知
        lastNotificationKey = null
        serviceStarted = false
        runCatching {
            appContext.stopService(Intent(appContext, DualEarService::class.java))
        }
        DualEarNotifications.cancel(appContext)
    }

    private fun clearEar(side: EarSide) {
        val ear = ears?.get(side) ?: return
        ear.wantPlay = false
        ear.generation++
        ear.resolveJob?.cancel()
        ear.player.stop()
        ear.player.clearMediaItems()
        ear.queue = emptyList()
        ear.queueIndex = -1
        updateEar(side) { EarState(volume = it.volume, mode = ear.mode) }
        if (_state.value.left.song == null && _state.value.right.song == null) {
            _state.update { it.copy(active = false) }
        }
    }

    // ------------------------------------------------------------ 内部

    private fun ensureEars(): Map<EarSide, Ear> {
        ears?.let { return it }
        val created = EarSide.entries.associateWith { side ->
            val processor = EarChannelProcessor(side)
            val factory = object : DefaultRenderersFactory(appContext) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): AudioSink = DefaultAudioSink.Builder(context)
                    // 关 float 输出：声道处理器只收 PCM16，
                    // float 旁路会让两耳都听得到，隔离就假了
                    .setEnableFloatOutput(false)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf<AudioProcessor>(processor))
                    .build()
            }
            val dataSourceFactory = HeaderAwareDataSources.create(
                context = appContext,
                headersFor = { uri -> urlResolver.headersFor(uri.toString()) },
                // 流量计量：双耳播放同样是真实播放流量，按这只耳朵的歌归因
                onNetworkBytes = { bytes ->
                    dataUsage.record(
                        platformKey = _state.value.ear(side).song?.source?.apiValue
                            ?: DataUsageLogic.OTHER_PLATFORM,
                        category = DataCategory.PLAYBACK,
                        bytes = bytes,
                    )
                },
            )
            val player = ExoPlayer.Builder(appContext)
                .setRenderersFactory(factory)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    /* handleAudioFocus = */ false,
                )
                .setHandleAudioBecomingNoisy(true)
                // 缓冲同主播放器回旧版 Media3 默认 LoadControl
                .build()
            val ear = Ear(side, processor, player)
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    syncEar(side)
                    if (playbackState == Player.STATE_ENDED) {
                        autoAdvance(side)
                    }
                    refreshNotification()
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    syncEar(side)
                    refreshNotification()
                }

                override fun onPlayerError(error: PlaybackException) {
                    updateEar(side) {
                        it.copy(
                            isPlaying = false,
                            isBuffering = false,
                            error = "这只耳朵播放失败：${error.errorCodeName}",
                        )
                    }
                    refreshNotification()
                }
            })
            ear
        }
        ears = created
        return created
    }

    /**
     * 一只耳朵播完自动下一首（各自队列/模式）。
     * 顺序模式到队尾就停在这只耳朵（ended 态如实显示），另一耳不受影响；
     * 解析失败不自动连跳（错误如实留在卡片/通知，用户手动下一首）。
     */
    private fun autoAdvance(side: EarSide) {
        val ear = ears?.get(side) ?: return
        // 暂停意图下贴尾 ENDED 不自动下一首（同主播放器口径）
        if (ear.advancing || !_state.value.active || !ear.wantPlay) return
        val next = DualEarQueueLogic.autoNextIndex(
            currentIndex = ear.queueIndex,
            queueSize = ear.queue.size,
            mode = ear.mode,
            shuffleCandidate = shuffleCandidate(ear.queue.size),
        ) ?: return
        ear.advancing = true
        playEar(side, ear.queue, next)
    }

    /**
     * 前台通知同步：内容指纹变了才重发（进度 tick 不刷通知）。
     * 服务拉起失败（后台启动限制）时退回普通通知——控制仍可用，
     * 只是进程保活弱一档，不假装前台服务已起来。
     */
    private fun refreshNotification() {
        val state = _state.value
        if (!state.active) return
        val key = DualEarNotificationLogic.contentKey(
            left = DualEarNotificationLogic.EarLine(
                song = state.left.song,
                isPlaying = state.left.isPlaying,
                queueIndex = state.left.queueIndex,
                queueSize = state.left.queueSize,
                mode = state.left.mode,
            ),
            right = DualEarNotificationLogic.EarLine(
                song = state.right.song,
                isPlaying = state.right.isPlaying,
                queueIndex = state.right.queueIndex,
                queueSize = state.right.queueSize,
                mode = state.right.mode,
            ),
        )
        if (key == lastNotificationKey) return
        lastNotificationKey = key
        if (!serviceStarted) {
            serviceStarted = runCatching {
                ContextCompat.startForegroundService(
                    appContext,
                    Intent(appContext, DualEarService::class.java),
                )
                true
            }.getOrDefault(false)
        }
        DualEarNotifications.post(appContext, state)
    }

    /** 主播放器被重新播放 → 双耳让路（只挂一次观察） */
    private fun watchMainPlayer() {
        if (watchingMain) return
        watchingMain = true
        scope.launch {
            mainPlayer.state.collect { main ->
                if (main.isPlaying && _state.value.active) stopAll()
            }
        }
    }

    private fun startTicking() {
        if (tickJob?.isActive == true) return
        tickJob = scope.launch {
            while (isActive && _state.value.active) {
                EarSide.entries.forEach { syncEar(it) }
                delay(TICK_MS)
            }
        }
    }

    private fun syncEar(side: EarSide) {
        val ear = ears?.get(side) ?: return
        val player = ear.player
        updateEar(side) { current ->
            if (current.song == null) {
                current
            } else {
                current.copy(
                    isPlaying = player.isPlaying,
                    isBuffering = player.playbackState == Player.STATE_BUFFERING,
                    positionMs = player.currentPosition.coerceAtLeast(0L),
                    durationMs = player.duration
                        .takeIf { it > 0L } ?: current.durationMs,
                    ended = player.playbackState == Player.STATE_ENDED,
                )
            }
        }
    }

    private fun updateEar(side: EarSide, transform: (EarState) -> EarState) {
        _state.update { state ->
            when (side) {
                EarSide.LEFT -> state.copy(left = transform(state.left))
                EarSide.RIGHT -> state.copy(right = transform(state.right))
            }
        }
    }

    private fun requestFocus() {
        val manager = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AndroidAudioAttributes.Builder()
                        .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
                        .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            focusRequest = request
            manager.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            manager.requestAudioFocus(
                focusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN,
            )
        }
    }

    private fun abandonFocus() {
        val manager = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { manager.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            manager.abandonAudioFocus(focusListener)
        }
    }

    private companion object {
        const val TICK_MS = 500L
    }
}
