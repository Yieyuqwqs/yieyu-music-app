package com.yieyu.core.player

import android.content.Context
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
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
 * 音质跟随主播放器当前档位。不进 MediaSession/通知栏——
 * 双耳是坐下来玩的模式，锁屏控制仍归主播放器，界面如实说明。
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(DualEarState())
    val state: StateFlow<DualEarState> = _state.asStateFlow()

    private class Ear(
        val side: EarSide,
        val processor: EarChannelProcessor,
        val player: ExoPlayer,
    ) {
        var resolveJob: Job? = null
        /** 代次：换歌/停止后旧解析结果作废，防串台 */
        var generation: Long = 0L
        /** 解析完成后要恢复到的进度（左右互换用）；0 = 从头 */
        var pendingSeekMs: Long = 0L
    }

    private var ears: Map<EarSide, Ear>? = null
    private var tickJob: Job? = null
    private var focusRequest: AudioFocusRequest? = null
    private var watchingMain = false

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

    /** 给某只耳朵选歌并播放（另一耳不受影响） */
    fun play(side: EarSide, song: Song) {
        val ear = ensureEars().getValue(side)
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
                ear.player.play()
                updateEar(side) {
                    it.copy(sourceSwitchNote = cached.sourceSwitchNote)
                }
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
            }
        }
        startTicking()
    }

    fun toggle(side: EarSide) {
        val ear = ears?.get(side) ?: return
        if (_state.value.ear(side).song == null) return
        if (ear.player.isPlaying || ear.player.playWhenReady) {
            ear.player.pause()
        } else {
            mainPlayer.pause()
            requestFocus()
            if (_state.value.ear(side).ended) ear.player.seekTo(0L)
            ear.player.play()
            startTicking()
        }
        syncEar(side)
    }

    fun pauseBoth() {
        ears?.values?.forEach { it.player.pause() }
        EarSide.entries.forEach { syncEar(it) }
    }

    fun playBoth() {
        val current = ears ?: return
        if (!_state.value.active) return
        mainPlayer.pause()
        requestFocus()
        current.values.forEach { ear ->
            if (_state.value.ear(ear.side).song != null) {
                if (_state.value.ear(ear.side).ended) ear.player.seekTo(0L)
                ear.player.play()
            }
        }
        startTicking()
        EarSide.entries.forEach { syncEar(it) }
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

    /** 左右互换：两首歌换耳朵（从各自当前进度继续） */
    fun swap() {
        val current = _state.value
        val leftSong = current.left.song
        val rightSong = current.right.song
        if (leftSong == null && rightSong == null) return
        val leftPos = current.left.positionMs
        val rightPos = current.right.positionMs
        val leftVolume = current.left.volume
        val rightVolume = current.right.volume
        if (rightSong != null) play(EarSide.LEFT, rightSong) else clearEar(EarSide.LEFT)
        if (leftSong != null) play(EarSide.RIGHT, leftSong) else clearEar(EarSide.RIGHT)
        setVolume(EarSide.LEFT, leftVolume)
        setVolume(EarSide.RIGHT, rightVolume)
        // 解析是异步的：进度先记下，各自解析完成 prepare 后再 seek
        ears?.get(EarSide.LEFT)?.pendingSeekMs = rightPos
        ears?.get(EarSide.RIGHT)?.pendingSeekMs = leftPos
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
            left = EarState(volume = _state.value.left.volume),
            right = EarState(volume = _state.value.right.volume),
        )
    }

    private fun clearEar(side: EarSide) {
        val ear = ears?.get(side) ?: return
        ear.generation++
        ear.resolveJob?.cancel()
        ear.player.stop()
        ear.player.clearMediaItems()
        updateEar(side) { EarState(volume = it.volume) }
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
                .build()
            val ear = Ear(side, processor, player)
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    syncEar(side)
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    syncEar(side)
                }

                override fun onPlayerError(error: PlaybackException) {
                    updateEar(side) {
                        it.copy(
                            isPlaying = false,
                            isBuffering = false,
                            error = "这只耳朵播放失败：${error.errorCodeName}",
                        )
                    }
                }
            })
            ear
        }
        ears = created
        return created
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
