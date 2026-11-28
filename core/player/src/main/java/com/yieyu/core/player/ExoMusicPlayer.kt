package com.yieyu.core.player

import android.content.Context
import android.os.SystemClock
import android.content.Intent
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSource
import com.yieyu.core.player.audio.HeaderAwareDataSources
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.yieyu.core.domain.model.Song
import com.yieyu.core.player.data.PlaybackSnapshot
import com.yieyu.core.player.data.PlaybackStore
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.nativebridge.NativeAudioBridge
import com.yieyu.core.nativebridge.SpectrumAudioProcessor
import com.yieyu.core.player.audio.SpectrumRenderersFactory
import com.yieyu.core.player.service.PlaybackService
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * 唯一播放器实现：只播网络 URL 流，不扫描本地文件、不做任何脚本解析。
 *
 * 音频链路：
 *   网络 PCM/MP3 -> MediaCodec -> [SpectrumAudioProcessor] -> AudioTrack
 *                                        |
 *                              JNI -> C/C++ (FFT 频谱 + 增益)
 */
@Singleton
class ExoMusicPlayer @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val urlProvider: PlayUrlProvider,
    private val store: PlaybackStore,
) : MusicPlayer {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** songId -> 已解析的播放地址 */
    /** songId -> 直链 + 请求头 */
    private val urlCache = ConcurrentHashMap<String, ResolvedSource>()

    /** 解析出的直链 -> 需要的请求头（供 DataSource 注入，防 403） */
    private val streamHeaders = ConcurrentHashMap<String, Map<String, String>>()

    /** songId -> Song，供懒解析时取用 */
    private val songRegistry = ConcurrentHashMap<String, Song>()

    private val resolver = ResolvingDataSource.Resolver { dataSpec ->
        resolveRequest(dataSpec)
    }

    private val httpFactory: DataSource.Factory = HeaderAwareDataSources.create(
        headersFor = { uri -> streamHeaders[uri.toString()].orEmpty() },
    )

    private val dataSourceFactory = ResolvingDataSource.Factory(
        httpFactory,
        resolver,
    )

    private val _spectrum = MutableStateFlow(FloatArray(NativeAudioBridge.BIN_COUNT))
    override val spectrum: StateFlow<FloatArray> = _spectrum.asStateFlow()

    /** 音频抽头：PCM16 -> C/C++ */
    private val spectrumProcessor = SpectrumAudioProcessor(
        onSpectrum = { bins -> _spectrum.value = bins },
    )

    private val exoPlayer: ExoPlayer = ExoPlayer.Builder(appContext)
        .setRenderersFactory(SpectrumRenderersFactory(appContext, spectrumProcessor))
        .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            /* handleAudioFocus = */ true,
        )
        .setHandleAudioBecomingNoisy(true)
        .build()

    /** 只给 MediaSessionService 用，UI 层永远拿不到 ExoPlayer */
    internal val player: ExoPlayer get() = exoPlayer

    private val _state = MutableStateFlow(PlaybackState())
    override val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private var isReleased = false
    private var lastPersistMs = 0L
    @Volatile
    private var quality: AudioQuality = AudioQuality.HIGH

    private val listener = object : Player.Listener {

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val id = mediaItem?.mediaId ?: return
            val songs = _state.value.queue
            val index = songs.indexOfFirst { it.id == id }
            updateState {
                it.copy(
                    index = if (index >= 0) index else it.index,
                    currentSong = if (index >= 0) songs[index] else songRegistry[id],
                    positionMs = 0L,
                    durationMs = if (index >= 0) songs[index].durationMs else it.durationMs,
                    isCompleted = false,
                )
            }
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
            // 地址可能过期，清掉缓存，下次重试会重新拉取
            _state.value.currentSong?.let { urlCache.remove(it.id) }
            updateState {
                it.copy(
                    isBuffering = false,
                    isPlaying = false,
                    error = error.message ?: "播放失败",
                )
            }
        }
    }

    init {
        exoPlayer.addListener(listener)
        scope.launch { progressTicker() }
        scope.launch { restore() }
    }

    override fun setQueue(songs: List<Song>, startIndex: Int) {
        if (isReleased) return
        if (songs.isEmpty()) {
            stop()
            return
        }

        val index = startIndex.coerceIn(0, songs.lastIndex)
        songs.forEach { songRegistry[it.id] = it }

        exoPlayer.setMediaItems(songs.map(::toMediaItem), index, 0L)
        applyPlayMode(_state.value.playMode)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true

        _state.update {
            it.copy(
                queue = songs,
                index = index,
                currentSong = songs[index],
                positionMs = 0L,
                durationMs = songs[index].durationMs,
                isCompleted = false,
                error = null,
            )
        }
        startPlaybackService()
        persist()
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
        exoPlayer.play()
        updateState { it.copy(error = null) }
    }

    override fun toggle() {
        if (_state.value.isPlaying) pause() else resume()
    }

    override fun playAt(index: Int) {
        if (isReleased) return
        val queue = _state.value.queue
        if (index !in queue.indices) return
        exoPlayer.seekTo(index, 0L)
        exoPlayer.playWhenReady = true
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
        exoPlayer.playWhenReady = true
    }

    override fun previous() {
        if (isReleased) return
        when {
            exoPlayer.currentPosition > RESTART_THRESHOLD_MS -> exoPlayer.seekTo(0L)
            exoPlayer.hasPreviousMediaItem() -> exoPlayer.seekToPreviousMediaItem()
            else -> exoPlayer.seekTo(0L)
        }
        exoPlayer.playWhenReady = true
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
        urlCache.clear()
        updateState { it.copy(quality = quality) }

        // 立即按新音质重载当前曲目，保持播放位置
        val snapshot = _state.value
        val songs = snapshot.queue
        val index = exoPlayer.currentMediaItemIndex
        if (songs.isNotEmpty() && index in songs.indices) {
            val position = exoPlayer.currentPosition.coerceAtLeast(0L)
            exoPlayer.setMediaItems(songs.map(::toMediaItem), index, position)
            exoPlayer.prepare()
            exoPlayer.playWhenReady = snapshot.isPlaying
        }
        persist()
    }

    override fun setGain(gain: Float) {
        val clamped = gain.coerceIn(0.1f, 4.0f)
        spectrumProcessor.gain = clamped
        updateState { it.copy(gain = clamped) }
        persist()
    }

    override fun stop() {
        if (!isReleased) {
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
        }
        _state.value = PlaybackState()
        persist()
        resetSpectrum()
    }

    override fun release() {
        if (isReleased) return
        isReleased = true
        exoPlayer.removeListener(listener)
        exoPlayer.release()
        scope.cancel()
    }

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
        spectrumProcessor.gain = snapshot.gain
        applyPlayMode(snapshot.playMode)
        snapshot.queue.forEach { songRegistry[it.id] = it }

        exoPlayer.setMediaItems(
            snapshot.queue.map(::toMediaItem),
            snapshot.index,
            snapshot.positionMs,
        )
        exoPlayer.prepare()
        exoPlayer.playWhenReady = false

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
    }

    private fun resetSpectrum() {
        _spectrum.value = FloatArray(NativeAudioBridge.BIN_COUNT)
    }

    private fun toMediaItem(song: Song): MediaItem = MediaItem.Builder()
        .setMediaId(song.id)
        .setUri(Uri.parse(MEDIA_URI_PREFIX + Uri.encode(song.id)))
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(song.title)
                .setArtist(song.artist)
                .setArtworkUri(song.coverUrl?.takeIf { it.isNotBlank() }?.let(Uri::parse))
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .build(),
        )
        .build()

    /** 在 ExoPlayer 的加载线程上被调用；允许阻塞，所以这里可以 runBlocking 拉地址 */
    private fun resolveRequest(dataSpec: DataSpec): DataSpec {
        val rawId = dataSpec.uri.lastPathSegment
            ?: throw IOException("非法的媒体地址：${dataSpec.uri}")

        val songId = Uri.decode(rawId)
        val source = urlCache[songId] ?: resolveBlocking(songId)
        if (source.headers.isNotEmpty()) {
            streamHeaders[source.url] = source.headers
        }
        val url = source.url
        return dataSpec.buildUpon().setUri(Uri.parse(url)).build()
    }

    /** 失败统一转成 IOException，避免 RuntimeException 直接打到播放线程 */
    private fun resolveBlocking(songId: String): ResolvedSource {
        val song = songRegistry[songId] ?: throw IOException("找不到歌曲：$songId")
        val resolved: ResolvedSource = try {
            runBlocking { urlProvider.resolve(song, quality) }
        } catch (e: Exception) {
            throw IOException("获取播放地址失败：$songId", e)
        }
        urlCache[songId] = resolved
        return resolved
    }

    private fun startPlaybackService() {
        runCatching {
            appContext.startService(Intent(appContext, PlaybackService::class.java))
        }
    }

    private suspend fun progressTicker() {
        while (currentCoroutineContext().isActive) {
            if (!isReleased &&
                exoPlayer.mediaItemCount > 0 &&
                (exoPlayer.isPlaying || exoPlayer.playbackState == Player.STATE_BUFFERING)
            ) {
                val position = exoPlayer.currentPosition.coerceAtLeast(0L)
                val duration = exoPlayer.duration.takeIf { it > 0L } ?: _state.value.durationMs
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

    private fun updateState(block: (PlaybackState) -> PlaybackState) {
        if (isReleased) return
        _state.update(block)
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 500L
        const val RESTART_THRESHOLD_MS = 3_000L
        const val MEDIA_URI_PREFIX = "yieyu://song/"
        const val USER_AGENT = "YieYuMusic/1.0 (Android)"
        const val PERSIST_INTERVAL_MS = 10_000L
    }
}
