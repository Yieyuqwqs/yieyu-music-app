package com.yieyu.core.player

import android.content.Context
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.yieyu.core.domain.model.Song
import com.yieyu.core.nativebridge.NativeDjMix
import com.yieyu.core.nativebridge.SpectrumAudioProcessor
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

/** DJ 碟位 */
enum class DjDeck { A, B }

/** 一台 deck 的状态 */
data class DjDeckState(
    val song: Song? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    /** deck 推子音量 0..1（与交叉推子增益相乘） */
    val volume: Float = 1f,
    /** tempo 推子百分比 -8..+8（黑胶式变速变调） */
    val tempoPercent: Float = 0f,
    /** 实测/缓存 BPM；null = 还没测出来，如实显示分析中 */
    val bpm: Float? = null,
    val bpmConfidence: Float = 0f,
    /** BPM 来源：缓存特征 / 本碟实时分析 */
    val bpmFromCache: Boolean = false,
    val error: String? = null,
    val sourceSwitchNote: String? = null,
    val ended: Boolean = false,
) {
    /** 当前速度比 */
    val tempoRatio: Float get() = 1f + tempoPercent / 100f

    /** 有效 BPM（原 BPM × 速度比）；未知为 null */
    val effectiveBpm: Float? get() = bpm?.times(tempoRatio)
}

data class DjState(
    val deckA: DjDeckState = DjDeckState(),
    val deckB: DjDeckState = DjDeckState(),
    /** 交叉推子 -1 全 A .. +1 全 B */
    val crossfader: Float = 0f,
    val active: Boolean = false,
) {
    fun deck(deck: DjDeck): DjDeckState = if (deck == DjDeck.A) deckA else deckB

    /** 两碟有效 BPM 差（B-A）；任一未知为 null */
    val bpmDelta: Float?
        get() {
            val a = deckA.effectiveBpm ?: return null
            val b = deckB.effectiveBpm ?: return null
            return b - a
        }
}

/**
 * DJ 双碟混音台：两台独立 ExoPlayer 真混音（系统混音器叠加），
 * 交叉推子走 C++ 等功率增益律（[NativeDjMix]，中点不凹陷），
 * 每碟挂 [SpectrumAudioProcessor] 抽头实时测 BPM（与主播放器同一
 * 内核），缓存特征先行显示、实测置信够了再覆盖。
 *
 * 对齐辅助：tempo 推子 ±8% 黑胶式变速变调（PlaybackParameters
 * speed=pitch=ratio）；「同步」把目标碟速度比设到两碟 BPM 相等，
 * 超程如实报不可达（贴边 + 界面标注差多少），不假装对齐。
 * 不做自动 beatgrid 相位锁定——本地分析只有 BPM 没有拍点相位，
 * 假装锁相位是假功能；界面给 BPM 差与推子，用户耳朵对拍。
 *
 * 与主播放器互斥同双耳：任一碟播 → 主播放器暂停；主播放器被
 * 重新播放 → DJ 让路停止。播放器懒创建、[stopAll] 释放，内存
 * 不常驻。不进 MediaSession/通知栏（坐下来玩的模式，如实说明）。
 */
@Singleton
class DjPlayer @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val urlResolver: UrlResolver,
    private val mainPlayer: MusicPlayer,
) {
    // 拉流与主播放器同一旧口径：DefaultHttpDataSource + 跨协议
    // 重定向跟随（见 LegacyStreamingPolicy），http 直链直接播。
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(DjState())
    val state: StateFlow<DjState> = _state.asStateFlow()

    private class Deck(
        val id: DjDeck,
        val processor: SpectrumAudioProcessor,
        val player: ExoPlayer,
    ) {
        var resolveJob: Job? = null
        var generation: Long = 0L
    }

    private var decks: Map<DjDeck, Deck>? = null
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

    fun loadAndPlay(deck: DjDeck, song: Song) {
        val target = ensureDecks().getValue(deck)
        mainPlayer.pause()
        requestFocus()
        watchMainPlayer()
        val generation = ++target.generation
        target.resolveJob?.cancel()
        target.processor.resetTempoKey()
        updateDeck(deck) {
            it.copy(
                song = song,
                isBuffering = true,
                isPlaying = false,
                positionMs = 0L,
                durationMs = song.durationMs,
                bpm = null,
                bpmConfidence = 0f,
                bpmFromCache = false,
                error = null,
                sourceSwitchNote = null,
                ended = false,
            )
        }
        _state.update { it.copy(active = true) }
        target.player.stop()
        target.resolveJob = scope.launch {
            // 缓存 BPM 先行：有就立刻能对齐，不等实测
            runCatching {
                val key = "${song.source.name}|${song.id}"
                mainPlayer.audioFeaturesSnapshot()[key]?.let { features ->
                    if (generation == target.generation && features.hasBpm) {
                        updateDeck(deck) {
                            it.copy(
                                bpm = features.bpm,
                                bpmConfidence = features.bpmConfidence,
                                bpmFromCache = true,
                            )
                        }
                    }
                }
            }
            try {
                val quality = mainPlayer.state.value.effectiveQuality
                val cached = urlResolver.resolve(song, quality)
                if (generation != target.generation) return@launch
                target.player.setMediaItem(
                    MediaItem.Builder().setUri(Uri.parse(cached.url)).build(),
                )
                applyDeckVolume(deck)
                applyTempo(deck)
                target.player.prepare()
                target.player.play()
                updateDeck(deck) { it.copy(sourceSwitchNote = cached.sourceSwitchNote) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation != target.generation) return@launch
                updateDeck(deck) {
                    it.copy(
                        isBuffering = false,
                        isPlaying = false,
                        error = "这台碟没播成：${e.message ?: "解析失败"}",
                    )
                }
            }
        }
        startTicking()
    }

    fun toggle(deck: DjDeck) {
        val target = decks?.get(deck) ?: return
        if (_state.value.deck(deck).song == null) return
        if (target.player.isPlaying || target.player.playWhenReady) {
            target.player.pause()
        } else {
            mainPlayer.pause()
            requestFocus()
            if (_state.value.deck(deck).ended) target.player.seekTo(0L)
            target.player.play()
            startTicking()
        }
        syncDeck(deck)
    }

    fun pauseBoth() {
        decks?.values?.forEach { it.player.pause() }
        DjDeck.entries.forEach { syncDeck(it) }
    }

    fun seekTo(deck: DjDeck, positionMs: Long) {
        decks?.get(deck)?.player?.seekTo(positionMs.coerceAtLeast(0L))
        syncDeck(deck)
    }

    /** deck 推子音量 0..1 */
    fun setDeckVolume(deck: DjDeck, volume: Float) {
        updateDeck(deck) { it.copy(volume = volume.coerceIn(0f, 1f)) }
        applyDeckVolume(deck)
    }

    /** 交叉推子 -1..1（等功率律，拖动跟手直接下发音量） */
    fun setCrossfader(x: Float) {
        _state.update { it.copy(crossfader = x.coerceIn(-1f, 1f)) }
        applyDeckVolume(DjDeck.A)
        applyDeckVolume(DjDeck.B)
    }

    /** tempo 推子 -8..+8%（黑胶式：速度与音调同比例） */
    fun setTempoPercent(deck: DjDeck, percent: Float) {
        updateDeck(deck) { it.copy(tempoPercent = percent.coerceIn(-8f, 8f)) }
        applyTempo(deck)
    }

    /**
     * 把 [deck] 的 BPM 对齐到另一碟。返回说明文案（对齐了/超程差多少/
     * BPM 还没测出来），界面原样显示，不假装。
     */
    fun syncToOther(deck: DjDeck): String {
        val other = if (deck == DjDeck.A) DjDeck.B else DjDeck.A
        val targetBpm = _state.value.deck(other).effectiveBpm
        val ownBpm = _state.value.deck(deck).bpm
        if (targetBpm == null || ownBpm == null) {
            return "BPM 还没测出来，先让两碟都播一会儿再同步"
        }
        val sync = NativeDjMix.syncRatio(targetBpm, ownBpm)
            ?: return "BPM 数据不足，同步不了"
        setTempoPercent(deck, (sync.ratio - 1f) * 100f)
        return if (sync.reachable) {
            "已对齐到 ${"%.1f".format(targetBpm)} BPM"
        } else {
            "超出 ±8% 推子行程，只能贴到 ${"%.1f".format(sync.effectiveBpm)} BPM，" +
                "还差 ${"%.1f".format(targetBpm - sync.effectiveBpm)}"
        }
    }

    /** 停掉双碟并释放播放器（退出 DJ 台）；主播放器不自动恢复 */
    fun stopAll() {
        decks?.values?.forEach { deck ->
            deck.generation++
            deck.resolveJob?.cancel()
            deck.player.stop()
            deck.player.clearMediaItems()
            deck.player.release()
        }
        decks = null
        tickJob?.cancel()
        tickJob = null
        abandonFocus()
        _state.value = DjState(crossfader = _state.value.crossfader)
    }

    // ------------------------------------------------------------ 内部

    private fun applyDeckVolume(deck: DjDeck) {
        val target = decks?.get(deck) ?: return
        val gains = NativeDjMix.crossfadeGains(_state.value.crossfader)
        val crossGain = if (deck == DjDeck.A) gains.gainA else gains.gainB
        target.player.volume = (_state.value.deck(deck).volume * crossGain)
            .coerceIn(0f, 1f)
    }

    private fun applyTempo(deck: DjDeck) {
        val target = decks?.get(deck) ?: return
        val ratio = _state.value.deck(deck).tempoRatio
        target.player.playbackParameters = PlaybackParameters(ratio, ratio)
    }

    private fun ensureDecks(): Map<DjDeck, Deck> {
        decks?.let { return it }
        val created = DjDeck.entries.associateWith { id ->
            val processor = SpectrumAudioProcessor()
            val factory = object : DefaultRenderersFactory(appContext) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): AudioSink = DefaultAudioSink.Builder(context)
                    // 关 float 输出：抽头处理器按 PCM16 工作测 BPM，
                    // float 旁路会让 BPM 测不到（如实优先于音质旁路）
                    .setEnableFloatOutput(false)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf<AudioProcessor>(processor))
                    .build()
            }
            val dataSourceFactory = HeaderAwareDataSources.create(
                context = appContext,
                headersFor = { uri -> urlResolver.headersFor(uri.toString()) },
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
            val deck = Deck(id, processor, player)
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) = syncDeck(id)
                override fun onIsPlayingChanged(isPlaying: Boolean) = syncDeck(id)
                override fun onPlayerError(error: PlaybackException) {
                    updateDeck(id) {
                        it.copy(
                            isPlaying = false,
                            isBuffering = false,
                            error = "这台碟播放失败：${error.errorCodeName}",
                        )
                    }
                }
            })
            deck
        }
        decks = created
        return created
    }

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
                DjDeck.entries.forEach { syncDeck(it) }
                delay(TICK_MS)
            }
        }
    }

    private fun syncDeck(deck: DjDeck) {
        val target = decks?.get(deck) ?: return
        val player = target.player
        // 实测 BPM：置信够了覆盖缓存值（本碟正在播的这首最可信）
        val snapshot = runCatching { target.processor.tempoKeySnapshot() }.getOrNull()
        updateDeck(deck) { current ->
            if (current.song == null) {
                current
            } else {
                val measured = snapshot?.takeIf {
                    it.bpm > 0f && it.bpmConfidence >= MEASURED_MIN_CONFIDENCE
                }
                current.copy(
                    isPlaying = player.isPlaying,
                    isBuffering = player.playbackState == Player.STATE_BUFFERING,
                    positionMs = player.currentPosition.coerceAtLeast(0L),
                    durationMs = player.duration.takeIf { it > 0L }
                        ?: current.durationMs,
                    ended = player.playbackState == Player.STATE_ENDED,
                    bpm = measured?.bpm ?: current.bpm,
                    bpmConfidence = measured?.bpmConfidence ?: current.bpmConfidence,
                    bpmFromCache = if (measured != null) false else current.bpmFromCache,
                )
            }
        }
    }

    private fun updateDeck(deck: DjDeck, transform: (DjDeckState) -> DjDeckState) {
        _state.update { state ->
            when (deck) {
                DjDeck.A -> state.copy(deckA = transform(state.deckA))
                DjDeck.B -> state.copy(deckB = transform(state.deckB))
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
        const val MEASURED_MIN_CONFIDENCE = 0.45f
    }
}
