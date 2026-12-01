package com.yieyu.core.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.ArtworkSource
import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.domain.repository.PlaybackSettings
import com.yieyu.core.nativebridge.NativeAudioBridge
import com.yieyu.core.nativebridge.SpectrumAudioProcessor
import com.yieyu.core.player.artwork.ArtworkCache
import com.yieyu.core.player.audio.HeadTracker
import com.yieyu.core.player.audio.HiresAudioProcessor

import com.yieyu.core.player.audio.HeaderAwareDataSources

import com.yieyu.core.player.audio.SpectrumRenderersFactory
import com.yieyu.core.player.data.PlaybackSnapshot
import com.yieyu.core.player.data.PlaybackStore
import com.yieyu.core.player.playback.UrlResolver
import com.yieyu.core.player.service.NotificationProbe
import com.yieyu.core.player.service.PlaybackServiceStarter
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 唯一播放器实现：只播网络 URL 流，不扫描本地文件、不做任何脚本解析。
 *
 * 第 10 轮（P2）改造要点：
 * 1. **DataSource 不再联网**：`resolveFromCache` 只查 [UrlResolver] 的 LRU 缓存，未命中抛
 *    [UrlNotReadyException]，由播放器异步补齐再 `prepare()` 重试 —— 旧实现是在 Loader 线程里
 *    `runBlocking` 解析，切歌/seek 会被卡住、真实错误也被吞成一句 IOException。
 * 2. **缓存带 TTL**：直链寿命由解析服务的 `_cacheTTL` / `expi` 决定，且硬性不超过 5 分钟。
 * 3. **失败自愈**：地址过期 → 清缓存重解析；还是不行 → 逐档降音质；再不行 → 跳过这首歌
 *    （单曲循环/队列只有一首时不跳，只报错）。
 * 4. **预取下一首**：切歌瞬间少一次网络往返。
 */
@Singleton
class ExoMusicPlayer @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val urlResolver: UrlResolver,
    private val store: PlaybackStore,
    private val playbackSettings: PlaybackSettings,
    private val artworkCache: ArtworkCache,
    private val artworkSource: ArtworkSource,
    private val serviceStarter: PlaybackServiceStarter,
) : MusicPlayer {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 媒体音频用途；焦点是否要抢由「播放设置」决定，所以单独抽出来 */
    private val audioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    /** songId → Song（懒解析时要拿到标题/时长等）；上限 200 条，避免长队列无限涨 */
    private val songRegistry = object : LinkedHashMap<String, Song>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Song>?): Boolean =
            size > REGISTRY_CAPACITY
    }

    /** 每首歌当前实际使用的音质（失败降档后只影响这一首，不改用户的全局选择） */
    private val effectiveQuality = ConcurrentHashMap<String, AudioQuality>()

    private val resolver = ResolvingDataSource.Resolver { dataSpec -> resolveFromCache(dataSpec) }

    private val httpFactory = HeaderAwareDataSources.create(
        headersFor = { uri -> urlResolver.headersFor(uri.toString()) },
    )

    private val dataSourceFactory = ResolvingDataSource.Factory(httpFactory, resolver)

    private val _spectrum = MutableStateFlow(FloatArray(NativeAudioBridge.BIN_COUNT))
    override val spectrum: StateFlow<FloatArray> = _spectrum.asStateFlow()

    /** 升频（Hi-Res）：默认关。开了之后下一次管道重建（换歌/seek）才生效 */
    private val hiresProcessor = HiresAudioProcessor()

    /** 头追：传感器线程算姿态 → 处理器 → C 侧。没耳机也能用，只是听不出方向 */

    private val headTracker = HeadTracker(appContext) { pose ->
        spectrumProcessor.setHrtfListener(pose)
    }

    /** 抽头最后一条事件（音频线程写，UI 线程读） */

    private val tapDebug = java.util.concurrent.atomic.AtomicReference("(还没跑过)")

    /** 最近一次换房间到底有没有装到 IR（界面显示"真实 IR / 算法内核"用） */
    @Volatile
    private var irLoaded = false

    /** 上一次真正装载过 IR 的房间号：用来避免每次拖推子都重装 */
    private var lastIrPreset = -1


    /**
     * 音频抽头（第三版）：音频线程只把 PCM 交给 C 侧环形缓冲，
     * FFT 由下面的频谱拉取循环在 UI 线程做 —— 音频回调里没有 JNI 重活。
     *
     * 抽头不可用时处理器自己回退到"Kotlin 字节直传"，所以它不可能吃掉声音。
     */
    private val spectrumProcessor = SpectrumAudioProcessor(
        onDebug = { line ->
            // ⚠️ 这个回调跑在【音频线程】上：
            // - 绝不能碰 ExoPlayer（Media3 有线程亲和性，跨线程访问会抛
            //   IllegalStateException，被包成 ERROR_CODE_FAILED_RUNTIME_CHECK，
            //   直接把播放打断）
            // - 也不该做文件 IO（会把音频回调拖慢）
            // 所以这里只写一个原子变量，显示与落盘都在主线程的循环里做。
            tapDebug.set(line)
        },
    )

    private val exoPlayer: ExoPlayer = ExoPlayer.Builder(appContext)
        .setRenderersFactory(
            SpectrumRenderersFactory(
                appContext,
                spectrumProcessor,
                enableAudioTap = AUDIO_TAP_ENABLED,
                hires = hiresProcessor,
            ),
        )

        .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
        .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
        // 耳机拔出/蓝牙断开：跟随播放设置里的焦点策略一起交给系统默认行为（暂停）
        .setHandleAudioBecomingNoisy(true)
        .build()

    /** 只给 MediaSessionService 用，UI 层永远拿不到 ExoPlayer */
    internal val player: ExoPlayer get() = exoPlayer

    private val _state = MutableStateFlow(PlaybackState())
    override val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private var isReleased = false
    private var lastPersistMs = 0L

    /** 黑匣子去重：只有状态/错误**变化**才记事件，否则 500ms 一条会把现场冲光 */
    private var lastProbeState = ""
    private var lastProbeError = ""


    @Volatile
    private var quality: AudioQuality = AudioQuality.HIGH

    private val listener = object : Player.Listener {

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val id = mediaItem?.mediaId ?: return
            // 换了歌：假无损的统计必须清零，否则会把上一首的频谱算到这一首头上
            spectrumProcessor.resetLossless()
            val songs = _state.value.queue
            val index = songs.indexOfFirst { it.id == id }
            updateState {
                it.copy(
                    index = if (index >= 0) index else it.index,
                    currentSong = if (index >= 0) songs[index] else songRegistry[id],
                    positionMs = 0L,
                    durationMs = if (index >= 0) songs[index].durationMs else it.durationMs,
                    isCompleted = false,
                    error = null,
                )
            }
            prefetchAhead()
            warmArtwork()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> updateState { it.copy(isBuffering = true) }
                Player.STATE_READY -> updateState {
                    val duration = exoPlayer.duration.takeIf { d -> d > 0L } ?: it.durationMs
                    it.copy(isBuffering = false, durationMs = duration)
                }
                Player.STATE_ENDED -> updateState {
                    it.copy(isBuffering = false, isPlaying = false, isCompleted = true)
                }
                Player.STATE_IDLE -> updateState { it.copy(isBuffering = false) }
                else -> Unit
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updateState { it.copy(isPlaying = isPlaying) }
            if (!isPlaying) resetSpectrum()
        }

        override fun onPlayerError(error: PlaybackException) {
            val cause = error.cause
            if (cause is UrlNotReadyException) {
                // 正常路径：缓存里还没有地址（首次播放 / 切到没预取的那首）
                scope.launch { warmUpThenPrepare(cause.songId) }
            } else {
                scope.launch { recoverFromFailure(error) }
            }
        }
    }

    init {
        exoPlayer.addListener(listener)
        applyAudioFocusBehavior()
        scope.launch { progressTicker() }
        // 频谱拉取：FFT 发生在 UI 线程，音频线程只往环形缓冲里拷样本
        scope.launch {
            val bins = FloatArray(NativeAudioBridge.BIN_COUNT)
            while (true) {
                if (spectrumProcessor.analyze(bins) > 0) _spectrum.value = bins.copyOf()
                delay(50)
            }
        }
        // 诊断刷新与播放无关：暂停时也要能看见当前状态。
        // 这里在主线程（玩家创建线程）读 ExoPlayer 是安全的；
        // SAF 日志写入放到 IO 线程，并且只在抽头事件变化时才写。
        scope.launch {
            var lastReportedTap = ""
            while (true) {
                refreshAudioDebug()
                val tap = tapDebug.get()
                if (tap != lastReportedTap) {
                    lastReportedTap = tap
                    val line = tap
                    withContext(Dispatchers.IO) {
                        SpectrumAudioProcessor.debugSink?.invoke(line)
                    }
                }
                delay(500)
            }
        }
        scope.launch { restore() }
    }

    /**
     * 按播放设置决定要不要抢音频焦点。
     *
     * `handleAudioFocus = true` → 别的应用出声时暂停自己（系统标准行为）
     * `false` → 共同播放，不打断对方
     */
    private fun applyAudioFocusBehavior() {
        if (isReleased) return
        val wantsFocus = playbackSettings.options().audioFocus == AudioFocusBehavior.PAUSE
        runCatching { exoPlayer.setAudioAttributes(audioAttributes, wantsFocus) }
    }

    // ---------------------------------------------------------------- 队列

    override fun setQueue(songs: List<Song>, startIndex: Int) {
        if (isReleased) return
        if (songs.isEmpty()) {
            stop()
            return
        }

        // 用户可能刚在设置页改过「其他应用播放时」，每次起播重新应用一次
        applyAudioFocusBehavior()

        val index = startIndex.coerceIn(0, songs.lastIndex)
        songs.forEach { songRegistry[it.id] = it }

        _state.update {
            it.copy(
                queue = songs,
                index = index,
                currentSong = songs[index],
                positionMs = 0L,
                durationMs = songs[index].durationMs,
                isCompleted = false,
                isBuffering = true,
                error = null,
            )
        }
        startPlaybackService()
        persist()

        // 先把首曲地址拿到再 prepare：避免「先报一次 UrlNotReady 再自愈」的抖动
        scope.launch {
            val first = runCatching {
                urlResolver.resolve(songs[index], qualityFor(songs[index].id))
            }.getOrNull()
            if (isReleased) return@launch
            // 首曲直接用**解析好的真实直链**（坤音就是这么做的：MediaItem.fromUri(url)）。
            // 这样 ExoPlayer 从 URL 就能判断容器类型，不依赖自定义协议 + 懒解析；
            // 其余曲目仍用 yieyu:// 懒解析，自动切歌时才去取地址。
            exoPlayer.setMediaItems(
                songs.mapIndexed { i, song ->
                    toMediaItem(song, resolvedUrl = if (i == index) first?.url else null)
                },
                index,
                0L,
            )
            applyPlayMode(_state.value.playMode)
            exoPlayer.prepare()
            startPlayback()
            prefetchAhead()
            warmArtwork()
        }
    }

    override fun play(song: Song, queue: List<Song>) {
        val songs = queue.ifEmpty { listOf(song) }
        val index = songs.indexOfFirst { it.id == song.id }.coerceAtLeast(0)
        setQueue(songs, index)
    }

    override fun pause() {
        if (isReleased) return
        exoPlayer.pause()
        persist()
        resetSpectrum()
    }

    override fun resume() {
        if (isReleased) return

        if (exoPlayer.mediaItemCount == 0) {
            val snapshot = _state.value
            if (snapshot.queue.isNotEmpty()) {
                setQueue(snapshot.queue, snapshot.index.coerceAtLeast(0))
            }
            return
        }

        if (exoPlayer.playbackState == Player.STATE_ENDED) {
            exoPlayer.seekToDefaultPosition()
        }
        if (exoPlayer.playbackState == Player.STATE_IDLE) {
            exoPlayer.prepare()
        }
        exoPlayer.play()
        serviceStarter.ensureStarted()
        updateState { it.copy(error = null) }
    }

    override fun toggle() {
        if (_state.value.isPlaying) pause() else resume()
    }

    /**
     * 开始播的唯一入口：先保证播放服务活着，再推播放状态。
     *
     * 顺序不能反：服务不活时，自检行会记下 `svc=STOPPED`，
     * 而通知栏会是空的（MediaSession 只存在于服务里）。
     */
    private fun startPlayback() {
        exoPlayer.playWhenReady = true
        serviceStarter.ensureStarted()
    }

    override fun playAt(index: Int) {
        if (isReleased) return
        val queue = _state.value.queue
        if (index !in queue.indices) return
        exoPlayer.seekTo(index, 0L)
        startPlayback()
        prefetchAhead()
    }

    override fun setPlayMode(mode: PlayMode) {
        if (isReleased) return
        applyPlayMode(mode)
        updateState { it.copy(playMode = mode) }
        persist()
    }

    private fun applyPlayMode(mode: PlayMode) {
        exoPlayer.repeatMode = when (mode) {
            PlayMode.LIST_LOOP -> Player.REPEAT_MODE_ALL
            PlayMode.SINGLE_LOOP -> Player.REPEAT_MODE_ONE
            PlayMode.SHUFFLE -> Player.REPEAT_MODE_ALL
        }
        exoPlayer.shuffleModeEnabled = mode == PlayMode.SHUFFLE
    }

    override fun next() {
        if (isReleased) return
        if (!exoPlayer.hasNextMediaItem()) return
        exoPlayer.seekToNextMediaItem()
        startPlayback()
        prefetchAhead()
    }

    override fun previous() {
        if (isReleased) return
        when {
            exoPlayer.currentPosition > RESTART_THRESHOLD_MS -> exoPlayer.seekTo(0L)
            exoPlayer.hasPreviousMediaItem() -> exoPlayer.seekToPreviousMediaItem()
            else -> exoPlayer.seekTo(0L)
        }
        startPlayback()
    }

    override fun seekTo(positionMs: Long) {
        if (isReleased) return
        val duration = exoPlayer.duration.takeIf { it > 0L }
        val target = if (duration != null) {
            positionMs.coerceIn(0L, duration)
        } else {
            positionMs.coerceAtLeast(0L)
        }
        exoPlayer.seekTo(target)
        updateState { it.copy(positionMs = target, isCompleted = false) }
    }

    override fun setQuality(quality: AudioQuality) {
        if (isReleased || this.quality == quality) return
        this.quality = quality
        // 用户换了音质：所有按歌降档的记录作废
        effectiveQuality.clear()

        val snapshot = _state.value
        updateState { it.copy(quality = quality) }
        val songs = snapshot.queue
        val index = exoPlayer.currentMediaItemIndex
        if (songs.isNotEmpty() && index in songs.indices) {
            val position = exoPlayer.currentPosition.coerceAtLeast(0L)
            scope.launch {
                runCatching { urlResolver.resolve(songs[index], quality, force = true) }
                rebuild(songs, index, position, snapshot.isPlaying)
            }
        }
        persist()
    }

    override fun setEq(enabled: Boolean, gainsDb: FloatArray) {
        // EQ 挂在音频抽头的 C 会话上，所以这里只是把参数下发
        spectrumProcessor.setEq(enabled, gainsDb)
    }

    override fun setSurround(mode: Int, amount: Float, speedHz: Float) {
        spectrumProcessor.setSurround(mode, amount, speedHz)
    }

    override val reverbIrReady: Boolean
        get() = irLoaded

    override fun setReverbMix(dry: Float, wetGain: Float) {
        spectrumProcessor.setReverbMix(dry, wetGain)
    }


    override fun setReverb(preset: Int, wet: Float, irWav: ByteArray?) {
        // IR 在这里读：换房间就该由播放链路负责装载，不该依赖界面层先读到。
        // 只在**换了房间**时才重装 IR —— 拖混响量推子每帧都会发一次 ReverbChanged，
        // 每次都重建 256 个分区等于在音频线程门口砸门（卡顿、爆音都从这里来）。
        val needIr = preset != lastIrPreset
        val wav = when {
            irWav != null -> irWav
            needIr -> ReverbIr.read(appContext, preset)
            else -> null
        }
        if (needIr || preset <= 0) {
            irLoaded = wav != null
            lastIrPreset = preset
        }
        spectrumProcessor.setReverb(preset, wet, wav)
        /*
         * 换房间时把「这间房校准好的干湿量」一起套上（老项目的 mainGain / sendGain）。
         * 顺序必须在 setReverb 之后：setReverb 会按推子值重算 wetGain，会覆盖掉。
         * 拖推子时（needIr == false）不碰，用户的调整优先。
         */
        if (needIr) {
            ReverbIr.room(preset)?.let { room ->
                spectrumProcessor.setReverbMix(room.dry, room.wet)
            }
        }
    }


    /**
     * 头追空间音频：可用时才启动传感器。
     * 传感器线程只做数学 + 一次 JNI 下发（见 HeadTracker），音频线程不受影响。
     */
    /**
     * 升频：0 = 关；96_000 / 192_000 = 目标输出率。
     * 改完要强制重建音频管道才会生效，所以这里顺手 seek 回当前位置（会有极短静音）。
     */
    override fun setHiresTarget(targetRate: Int) {
        val next = if (targetRate <= 0) 0 else targetRate
        if (hiresProcessor.targetRate == next) return
        hiresProcessor.targetRate = next
        if (!isReleased) {
            // 触发一次管道重建：seek 到当前位置，AudioSink 会重新 configure
            val position = exoPlayer.currentPosition.coerceAtLeast(0L)
            exoPlayer.seekTo(position)
        }
    }

    override fun setHrtf(enabled: Boolean): Boolean {

        val ok = spectrumProcessor.setHrtf(enabled)
        if (ok && enabled) {
            headTracker.start()
        } else {
            headTracker.stop()
        }
        return ok
    }

    override fun setHrtfListener(values: FloatArray) {
        spectrumProcessor.setHrtfListener(values)
    }





    override fun setVinyl(
        enabled: Boolean,
        amount: Float,
        tube: Boolean,
        noise: Boolean,
        wow: Boolean,
    ) {
        spectrumProcessor.setVinyl(enabled, amount, tube, noise, wow)
    }

    override fun setGain(gain: Float) {
        val clamped = gain.coerceIn(SpectrumAudioProcessor.MIN_GAIN, SpectrumAudioProcessor.MAX_GAIN)
        spectrumProcessor.gain = clamped
        updateState { it.copy(gain = clamped) }
        persist()
    }

    override fun stop() {
        if (!isReleased) {
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
        }
        effectiveQuality.clear()
        _state.value = PlaybackState()
        persist()
        resetSpectrum()
    }

    override fun release() {
        if (isReleased) return
        isReleased = true
        // 先停传感器线程，再放播放器：否则传感器可能往已释放的会话下发姿态
        headTracker.stop()
        exoPlayer.removeListener(listener)

        exoPlayer.release()
        scope.cancel()
    }

    // ---------------------------------------------------------------- 地址解析

    /**
     * 只查缓存 —— 这个方法跑在 ExoPlayer 的 Loader 线程上，
     * **绝对不允许**出现网络/阻塞调用（旧实现就是在这里 runBlocking）。
     */
    private fun resolveFromCache(dataSpec: DataSpec): DataSpec {
        // 已经是真实直链 → 原样放行。
        // 少了这一句，会把 https 链接的 lastPathSegment 当歌曲 id 去查缓存，永远查不到。
        val scheme = dataSpec.uri.scheme
        if (scheme == "http" || scheme == "https") return dataSpec

        val rawId = dataSpec.uri.lastPathSegment ?: throw IOException("非法的媒体地址：${dataSpec.uri}")
        val songId = Uri.decode(rawId)
        val entry = urlResolver.peek(UrlResolver.keyOf(songId, qualityFor(songId)))
            ?: throw UrlNotReadyException(songId)
        // 请求头仍然按解析后的 URL 注入（HeaderAwareDataSources 会查 UrlResolver.headersFor）
        return dataSpec.buildUpon().setUri(Uri.parse(entry.url)).build()
    }

    /** 缓存里没有 → 异步解析 → 重新 prepare（ExoPlayer 会重新走 DataSource.open） */
    private suspend fun warmUpThenPrepare(songId: String) {
        if (isReleased) return
        val song = songRegistry[songId] ?: _state.value.queue.firstOrNull { it.id == songId } ?: return
        updateState { it.copy(isBuffering = true, error = null) }
        val resolved = runCatching { urlResolver.resolve(song, qualityFor(songId)) }
        if (isReleased) return
        resolved.onSuccess {
            if (exoPlayer.playbackState == Player.STATE_IDLE) {
                runCatching { exoPlayer.prepare() }
            }
        }.onFailure {
            recoverFromFailure(null)
        }
    }

    /**
     * 播放失败自愈：
     * 1. 清掉这首歌的缓存（多半是直链过期/被拒），
     * 2. 逐档降音质重试（只影响这一首），
     * 3. 到底了还不行 → 跳过；单曲循环或队列只有一首 → 只报错。
     */
    private suspend fun recoverFromFailure(error: PlaybackException?) {
        if (isReleased) return
        val snapshot = _state.value
        val song = snapshot.currentSong ?: return
        val message = error?.message ?: "播放失败"

        // 失败前先看一眼「这条直链是不是加密的」：清缓存之后就查不到了
        val wasEncrypted = urlResolver
            .peek(UrlResolver.keyOf(song.id, qualityFor(song.id)))
            ?.encrypted == true

        urlResolver.invalidate(song.id, qualityFor(song.id))

        while (!isReleased) {
            val next = degradeQuality(song.id) ?: break
            updateState { it.copy(isBuffering = true, error = null) }
            val ok = runCatching { urlResolver.resolve(song, next, force = true) }.isSuccess
            if (ok) {
                rebuild(snapshot.queue, snapshot.index, snapshot.positionMs, snapshot.isPlaying)
                return
            }
        }

        // 加密直链是"已知原因"的失败，必须说清楚，不能只甩一句 ExoPlayer 的原始异常
        val finalMessage = if (wasEncrypted) {
            "「${song.title}」拿到的是加密直链（服务端回了 ekey），当前版本还不支持解密。" +
                "把音质调低一档通常能拿到明文直链。"
        } else {
            message
        }

        val canSkip = playbackSettings.options().autoSkipOnError &&
            snapshot.queue.size > 1 &&
            snapshot.playMode != PlayMode.SINGLE_LOOP
        if (canSkip) {
            updateState { it.copy(isBuffering = false, isPlaying = false, error = "「${song.title}」播放失败，已跳过") }
            exoPlayer.seekToNextMediaItem()
            startPlayback()
        } else {
            updateState { it.copy(isBuffering = false, isPlaying = false, error = finalMessage) }
        }
    }

    private fun rebuild(queue: List<Song>, index: Int, positionMs: Long, playWhenReady: Boolean) {
        if (isReleased || queue.isEmpty()) return
        val safeIndex = index.coerceIn(0, queue.lastIndex)
        exoPlayer.setMediaItems(queue.map { toMediaItem(it) }, safeIndex, positionMs.coerceAtLeast(0L))
        applyPlayMode(_state.value.playMode)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = playWhenReady
        prefetchAhead()
    }

    /** 降一档音质，返回新的档位；已经到底返回 null */
    private fun degradeQuality(songId: String): AudioQuality? {
        val current = qualityFor(songId)
        val next = when (current) {
            AudioQuality.MASTER -> AudioQuality.FLAC_24BIT
            AudioQuality.FLAC_24BIT -> AudioQuality.FLAC
            AudioQuality.FLAC -> AudioQuality.HIGH
            AudioQuality.HIGH -> AudioQuality.STANDARD
            AudioQuality.STANDARD -> null
        } ?: return null
        effectiveQuality[songId] = next
        return next
    }

    private fun qualityFor(songId: String): AudioQuality = effectiveQuality[songId] ?: quality

    private fun prefetchAhead() {
        val snapshot = _state.value
        val from = (snapshot.index + 1).coerceAtLeast(0)
        if (from > snapshot.queue.lastIndex) return
        val next = snapshot.queue.subList(from, minOf(snapshot.queue.size, from + PREFETCH_COUNT))
        if (next.isEmpty()) return
        // 预取用「全局音质」，不用降档后的（降档只针对出问题的那一首）
        urlResolver.prefetch(scope, next, quality)
    }

    // ---------------------------------------------------------------- 持久化

    private fun persist() {
        val snapshot = _state.value
        if (snapshot.queue.isEmpty() || isReleased) return

        val position = if (exoPlayer.playbackState == Player.STATE_IDLE) {
            snapshot.positionMs
        } else {
            exoPlayer.currentPosition.coerceAtLeast(0L)
        }

        scope.launch {
            runCatching {
                store.save(
                    PlaybackSnapshot(
                        queue = snapshot.queue,
                        index = snapshot.index.coerceAtLeast(0),
                        positionMs = position,
                        playMode = snapshot.playMode,
                        quality = snapshot.quality,
                        gain = snapshot.gain,
                    ),
                )
            }
        }
    }

    private suspend fun restore() {
        val snapshot = runCatching { store.load() }.getOrNull() ?: return
        if (isReleased || snapshot.queue.isEmpty()) return

        quality = snapshot.quality
        // 必须 clamp：持久化里若残留 0（历史上允许过，或被别处写脏），
        // 增益器会把每个样本乘成 0 → 完全静音但进度照走。
        spectrumProcessor.gain = snapshot.gain.coerceIn(
            SpectrumAudioProcessor.MIN_GAIN,
            SpectrumAudioProcessor.MAX_GAIN,
        )
        applyPlayMode(snapshot.playMode)
        snapshot.queue.forEach { songRegistry[it.id] = it }

        _state.update {
            it.copy(
                queue = snapshot.queue,
                index = snapshot.index,
                currentSong = snapshot.queue[snapshot.index],
                positionMs = snapshot.positionMs,
                durationMs = snapshot.queue[snapshot.index].durationMs,
                playMode = snapshot.playMode,
                quality = snapshot.quality,
                gain = snapshot.gain,
            )
        }

        val current = snapshot.queue[snapshot.index]
        runCatching { urlResolver.resolve(current, quality) }
        if (isReleased) return
        exoPlayer.setMediaItems(
            snapshot.queue.map { toMediaItem(it) },
            snapshot.index,
            snapshot.positionMs,
        )
        exoPlayer.prepare()
        // 冷启动默认不自动播；「启动后自动播放」开了就接着播上次那首
        exoPlayer.playWhenReady = playbackSettings.options().autoPlayOnStart
        prefetchAhead()
    }

    private fun resetSpectrum() {
        _spectrum.value = FloatArray(NativeAudioBridge.BIN_COUNT)
    }

    /**
     * [resolvedUrl] 非空时用真实直链；否则用 `yieyu://song/{id}` 伪协议交给 ResolvingDataSource 懒解析。
     */
    private fun toMediaItem(song: Song, resolvedUrl: String? = null): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(song.title)
            .setArtist(song.artist)
            .setArtworkUri(song.coverUrl?.takeIf { it.isNotBlank() }?.let(Uri::parse))
            .setIsBrowsable(false)
            .setIsPlayable(true)
        // 命中封面缓存就直接带上：通知栏第一帧就有图，不用等网络
        artworkCache.peek(song.coverUrl)?.let { bytes ->
            metadata.setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        return MediaItem.Builder()
            .setMediaId(song.id)
            .setUri(Uri.parse(resolvedUrl ?: (MEDIA_URI_PREFIX + Uri.encode(song.id))))
            .setMediaMetadata(metadata.build())
            .build()
    }

    /**
     * 预取封面：只补"还没图、且不是当前正在播放"的那几首。
     *
     * 为什么不动当前这首：换 MediaItem 会重新准备播放源，为了封面去换一版
     * 换来的是切歌瞬间的毛刺——这个项目已经为"没有毛刺"付过太多学费。
     * 当前这首等下次被重建（重启/重新入队）时自然就有图了。
     */
    private fun warmArtwork() {
        val current = exoPlayer.currentMediaItemIndex
        if (current < 0) return
        val last = minOf(current + ARTWORK_AHEAD, exoPlayer.mediaItemCount - 1)
        if (last < current) return
        for (index in current..last) {
            val item = exoPlayer.getMediaItemAt(index)
            val url = item.mediaMetadata.artworkUri?.toString() ?: continue
            if (artworkCache.peek(url) != null) continue
            scope.launch {
                val bytes = artworkCache.ensure(url, artworkSource) ?: return@launch
                if (isReleased) return@launch
                // 只在它还没成为当前曲时替换，避免打断正在播放的那首
                if (index == exoPlayer.currentMediaItemIndex) return@launch
                if (index >= exoPlayer.mediaItemCount) return@launch
                val live = exoPlayer.getMediaItemAt(index)
                if (live.mediaId != item.mediaId) return@launch
                if (live.mediaMetadata.artworkData != null) return@launch
                exoPlayer.replaceMediaItem(index, withArtwork(live, bytes))
            }
        }
    }

    private fun withArtwork(item: MediaItem, bytes: ByteArray): MediaItem {
        val metadata = item.mediaMetadata.buildUpon()
            .setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .build()
        return item.buildUpon().setMediaMetadata(metadata).build()
    }

    private fun startPlaybackService() {
        // 起不来也要留下证据：Android 12 后台起服务会抛 ForegroundServiceStartNotAllowed，
        // 以前被 runCatching 吞掉，表现就是"歌在放、通知栏没东西"
        runCatching {
            appContext.startService(Intent(appContext, PlaybackService::class.java))
        }.onFailure { NotificationProbe.noteError(it) }
    }

    private suspend fun progressTicker() {
        while (currentCoroutineContext().isActive) {
            if (!isReleased &&
                exoPlayer.mediaItemCount > 0 &&
                (exoPlayer.isPlaying || exoPlayer.playbackState == Player.STATE_BUFFERING)
            ) {
                val position = exoPlayer.currentPosition.coerceAtLeast(0L)
                val duration = exoPlayer.duration.takeIf { d -> d > 0L } ?: _state.value.durationMs
                updateState { it.copy(positionMs = position, durationMs = duration) }

                val now = SystemClock.elapsedRealtime()
                if (now - lastPersistMs >= PERSIST_INTERVAL_MS) {
                    lastPersistMs = now
                    persist()
                }
            }
            delay(PROGRESS_INTERVAL_MS)
        }
    }

    /**
     * 把"抽头事件 + 播放器真实状态"合成一行诊断。
     *
     * 为什么要合成：只显示抽头那行时，看到 "flush" 无法区分
     * 「抽头没被调用」和「播放器根本没开始播」。把 playbackState / playWhenReady /
     * position 一起摆出来，一张截图就能判断断在哪一层。
     *
     * 2026-11-29 追加：把 playerError 的 message 也打出来。
     * 只给 errorCodeName（例如 ERROR_CODE_FAILED_RUNTIME_CHECK）等于没给，
     * 真正有用的是那句断言原文。
     */
    private fun refreshAudioDebug() {
        if (isReleased) return
        val state = when (exoPlayer.playbackState) {
            Player.STATE_IDLE -> "IDLE"
            Player.STATE_BUFFERING -> "BUFFERING"
            Player.STATE_READY -> "READY"
            Player.STATE_ENDED -> "ENDED"
            else -> "?"
        }
        val error = exoPlayer.playerError
        val errorText = when {
            error == null -> "-"
            else -> error.errorCodeName + ":" + (error.message ?: "-")
        }.take(160)
        val lossless = spectrumProcessor.pollLossless()?.short ?: "-"
        val items = exoPlayer.mediaItemCount
        val position = exoPlayer.currentPosition.coerceAtLeast(0L)
        val duration = exoPlayer.duration
        val line = "tap=" + tapDebug.get() +
            " | " + NotificationProbe.summary(appContext) +
            " | st=" + state +
            " want=" + exoPlayer.playWhenReady +
            " playing=" + exoPlayer.isPlaying +
            " items=" + items +
            " pos=" + position +
            " ll=" + lossless +
            " err=" + errorText
        _state.update { it.copy(audioDebug = line) }

        // 黑匣子：把"这一秒的真实状态"存进内存（500ms 一帧，24 帧约 12 秒）
        PlaybackProbe.record(
            state = state,
            want = exoPlayer.playWhenReady,
            playing = exoPlayer.isPlaying,
            items = items,
            posMs = position,
            durMs = duration,
            err = errorText,
            extra = "tap=" + tapDebug.get() + " ll=" + lossless,
        )
        if (state != lastProbeState) {
            PlaybackProbe.mark("状态 -> " + state + "（want=" + exoPlayer.playWhenReady + " items=" + items + "）")
            lastProbeState = state
        }
        if (error != null && errorText != lastProbeError) {
            PlaybackProbe.mark("播放器错误 -> " + errorText)
            lastProbeError = errorText
        }

    }

    private fun updateState(block: (PlaybackState) -> PlaybackState) {
        if (isReleased) return
        _state.update(block)
    }

    private companion object {
        /**
         * 频谱抽头开关。
         *
         * 现在是 **true**：调头改成了"不猜字节序"的写法，并配了三道保险：
         * 1. `SpectrumAudioProcessorTest` 逐字节断言 gain==1 时输入输出完全一致（CI 每个 run 都跑）；
         * 2. 处理器内部有 broken 保险丝，任何异常从此只做透传；
         * 3. 真机已经证明：关掉它时能出声，说明播放链路本身是通的。
         */
        const val AUDIO_TAP_ENABLED = true

        const val PROGRESS_INTERVAL_MS = 500L
        const val RESTART_THRESHOLD_MS = 3_000L
        const val MEDIA_URI_PREFIX = "yieyu://song/"
        const val PERSIST_INTERVAL_MS = 10_000L
        const val PREFETCH_COUNT = 2

        /** 封面预取窗口：当前曲往后 2 首（与音频预取同宽，别为一首歌拉一队请求） */
        const val ARTWORK_AHEAD = 2
        const val REGISTRY_CAPACITY = 200
    }
}
