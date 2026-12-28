package com.yieyu.core.player

import com.yieyu.core.domain.util.asBit
import com.yieyu.core.domain.util.finiteOrNull
import com.yieyu.core.domain.util.finiteOr
import com.yieyu.core.domain.util.finiteCoerceIn
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.core.content.FileProvider
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.MonoMode
import com.yieyu.core.domain.model.PodcastLogic
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongAudioFeatures
import com.yieyu.core.domain.repository.ArtworkSource
import com.yieyu.core.domain.repository.AudioEffectOptions
import com.yieyu.core.domain.repository.AudioEffectSettings
import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.domain.model.DataCategory
import com.yieyu.core.domain.model.HeadTrackingLogic
import com.yieyu.core.domain.model.PersonalHrtfProfile
import com.yieyu.core.domain.model.YawSmoother
import com.yieyu.core.domain.model.DataUsageLogic
import com.yieyu.core.domain.repository.CarLyricMode
import com.yieyu.core.domain.repository.DataUsageRepository
import com.yieyu.core.domain.repository.PlaybackOptions
import com.yieyu.core.domain.repository.PlaybackSettings
import com.yieyu.core.domain.repository.ResolveAttempt
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.repository.localUriString
import com.yieyu.core.nativebridge.NativeAudioBridge
import com.yieyu.core.nativebridge.SpectrumAudioProcessor
import com.yieyu.core.player.artwork.ArtworkCache
import com.yieyu.core.player.audio.BitPerfectLogic
import com.yieyu.core.player.audio.ChannelBalanceProcessor
import com.yieyu.core.player.audio.DsdExtractorsFactory
import com.yieyu.core.player.audio.DsdStreamInfo
import com.yieyu.core.player.audio.OutputFormat
import com.yieyu.core.player.audio.OutputFormatProbe
import com.yieyu.core.player.audio.UsbDacCapability
import com.yieyu.core.player.audio.UsbDacMonitor
import com.yieyu.core.player.audio.HeadTracker
import com.yieyu.core.player.audio.ReverseRenderer
import com.yieyu.core.player.audio.HiresAudioProcessor
import com.yieyu.core.player.audio.PersonalHrtfProcessor
import com.yieyu.core.player.audio.SpatialPlacementProcessor
import com.yieyu.core.player.settings.SpatialPlacementState
import com.yieyu.core.player.settings.SpatialPlacementStore
import com.yieyu.core.player.audio.HeaderAwareDataSources
import com.yieyu.core.nativebridge.NativeExpander
import com.yieyu.core.nativebridge.NativeLoudness
import com.yieyu.core.nativebridge.NativeMultiband
import com.yieyu.core.domain.util.IrLibrary
import com.yieyu.core.domain.util.LogRedactor
import com.yieyu.core.player.audio.SpectrumRenderersFactory
import com.yieyu.core.player.audio.VocoderAudioProcessor
import com.yieyu.core.player.audio.YieyuAudioProcessorChain
import com.yieyu.core.player.data.PlaybackSnapshot
import com.yieyu.core.player.data.PodcastStore
import com.yieyu.core.domain.codec.PlaybackRestore
import com.yieyu.core.player.data.PlaybackStore
import com.yieyu.core.player.data.TempoKeyCache
import com.yieyu.core.player.playback.AudioInterruptionController
import com.yieyu.core.player.playback.PlaybackFeatureMath
import com.yieyu.core.player.playback.PrefetchPolicy
import com.yieyu.core.player.playback.DefinitiveResolveFailure
import com.yieyu.core.player.playback.UrlResolver
import com.yieyu.core.player.service.PlaybackServiceStarter
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

/**
 * QueueKeeper：播放核心协作类（架构第五批拆器官）。
 * 函数体自 ExoMusicPlayer 逐字搬家，状态仍由门面持有（单一源头），
 * 本类只经 [host] 读门面状态、调门面委托，不与其它协作类直连。
 * 线程：与门面同（ExoPlayer 主线程；取链/探测在函数内既有 IO 协程）。
 */
internal class QueueKeeper(private val host: ExoMusicPlayer) {

    fun setQueue(songs: List<Song>, startIndex: Int) : Unit = with(host) {
            alive() ?: return
            songs.takeIf { it.isEmpty() }?.let {
                stop()
                return
            }

            // 用户可能刚在设置页改过「其他应用播放时」，每次起播重新应用一次
            applyAudioFocusBehavior()

            userTouched = true
            val gen = ++queueGen
            recoveryJob?.cancel()
            warmUpJob?.cancel()
            // 快速连点不同歌：旧首曲解析直接取消，别让它占着网络等代次作废
            setQueueJob?.cancel()
            consecutiveFailures = 0
            fallbackTried.clear()
            // 换队列前把上一首播客进度落盘（ticker 节流可能还没记到最新）
            recordPodcastProgress(
                _state.value.currentSong,
                _positionMs.value,
                _state.value.durationMs,
            )
            desiredPlayWhenReady = true
            queuePending = true
            pendingSeekMs = nextQueueSeekMs
            nextQueueSeekMs = null
            // 播客续播：本地/已下载内容且无显式起始进度时，从上次位置接着听
            pendingSeekMs = pendingSeekMs ?: songs[
                startIndex.coerceIn(0, songs.lastIndex)
            ].takeIf { featureOptions.podcastMode && it.isLocalFile() }
                ?.let {
                    PodcastLogic.resumePositionMs(podcastStore.entry(it.id))
                }
            // 新队列：A-B 点属于旧歌，清掉；淡化包络复位（新歌淡入走 transition）
            clearAbLoopInternal()
            fadeInJob?.cancel()
            setEnvelopeVolume(1f)

            val index = startIndex.coerceIn(0, songs.lastIndex)
            logPlayback(
                "setQueue size=${songs.size} index=$index " +
                    "platform=${songs[index].source.name} " +
                    "quality=${qualityFor(songs[index]).name}",
            )
            songs.forEach { songRegistry[keyOf(it)] = it }

            _state.update {
                it.copy(
                    queue = songs,
                    index = index,
                    currentSong = songs[index],
                    positionMs = 0L,
                    durationMs = songs[index].durationMs,
                    isCompleted = false,
                    isBuffering = true,
                    // 解析窗口内旧歌还在响，但 state 已是新歌：不能谎报新歌在播
                    isPlaying = false,
                    playWhenReady = true,
                    error = null,
                    actualQuality = null,
                    actualSource = null,
                    sourceSwitchNote = null,
                    isQualitySwitching = false,
                    // 书签/章节属于上一首，清掉等 refresh 按新歌重填
                    podcastBookmarks = emptyList(),
                    podcastChapters = emptyList(),
                )
            }
            _positionMs.value = pendingSeekMs ?: 0L
            refreshPodcastStateForCurrent()
            startPlaybackService()
            persist()

            // 秒播快路径：本地文件 / 直链已在缓存（刚播过）时同步落地 prepare，
            // 不进解析协程——点击这一帧就开始读文件/拉流。
            immediateFirstUrl(songs[index])?.let { immediate ->
                queuePending = false
                landQueue(songs, index, gen, first = immediate, firstError = null)
                return
            }

            // 先把首曲地址拿到再 prepare：避免「先报一次 UrlNotReady 再自愈」的抖动
            setQueueJob = scope.launch {
                var first: ExoMusicPlayer.CachedUrlRef? = null
                var firstError: String? = null
                // 解析期间用户切了音质：按新音质重解析首曲，别拿旧音质开播却显示新音质
                var landed = false
                while (!landed) {
                    val q = qualityFor(songs[index])
                    val outcome = resolveCatching(songs[index], q)
                    alive(gen) ?: return@launch
                    // 音质没在解析窗口被切走才落地；切走了循环按新档重解析
                    outcome.takeIf { qualityFor(songs[index]) == q }?.let {
                        first = it.cached?.let { cached -> ExoMusicPlayer.CachedUrlRef(cached.url) }
                        firstError = it.error
                        landed = true
                    }
                }
                queuePending = false
                landQueue(songs, index, gen, first = first, firstError = firstError)
            }
    }

    /** 队列落地：首曲地址已定（快路径同步 / 解析协程回来）后统一走这里。 */
    internal fun landQueue(
        songs: List<Song>,
        index: Int,
        gen: Long,
        first: ExoMusicPlayer.CachedUrlRef?,
        firstError: String?,
    ) : Unit = with(host) {
            exoPlayer.setMediaItems(
                songs.mapIndexed { i, song ->
                    toMediaItem(i, song, resolvedUrl = first?.url.takeIf { i == index })
                },
                index,
                pendingSeekMs ?: 0L,
            )
            pendingSeekMs = null
            applyPlayMode(_state.value.playMode)
            logPlayback(
                "prepare firstResolved=${first != null} " +
                    "playWhenReady=$desiredPlayWhenReady",
            )
            first ?: run {
                // 首曲解析已失败：绝不 prepare 懒解析地址再触发 warmUp→recover 把解析整链重跑——解析
                // 失败直接收尾（自动跳下一首或显示通道明细+重试），不重跑。
                exoPlayer.playWhenReady = desiredPlayWhenReady
                updateState { it.copy(isQualitySwitching = false) }
                // recover 是 suspend：快路径永不进这里（first 非空），
                // 异步路径原先就在协程里；统一 launch 保持调用方非阻塞
                scope.launch {
                    recoverFromFailure(
                        null, gen,
                        resolveError = firstError ?: "解析失败",
                    )
                }
                prefetchAhead()
                warmArtwork()
                return
            }
            exoPlayer.prepare()
            // 窗口内用户按了暂停：落队列但不回魂
            exoPlayer.playWhenReady = desiredPlayWhenReady
            // 焦点显式请求，不只靠 onPlayWhenReadyChanged 边沿：
            // 上一首 playWhenReady 本就是 true 时赋值不触发回调，焦点若已被放弃（设置切换/打断收尾）就没人重新请求。
            desiredPlayWhenReady.takeIf { it }?.let {
                interruptionController.onUserPlay()
                serviceStarter.ensureStarted(foreground = true)
            }
            updateState {
                it.copy(
                    playWhenReady = desiredPlayWhenReady,
                    isBuffering = desiredPlayWhenReady,
                    positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                    // 解析窗口内切的音质已按新档位落地，切换指示到此结束
                    isQualitySwitching = false,
                )
            }
            prefetchAhead()
            warmArtwork()
    }

    fun play(song: Song, queue: List<Song>) : Unit = with(host) {
            // 点的正是当前曲（复合键 source+id）：toggle 暂停/继续，不从头重播。
            // 「播放全部」点到当前曲同理——主流播放器都是这个语义。
            _state.value.currentSong?.takeIf {
                keyOf(it) == keyOf(song) && _state.value.queue.isNotEmpty()
            }?.let {
                toggle()
                return
            }
            val songs = queue.ifEmpty { listOf(song) }
            // 同一首歌在队列里出现两次时，优先认调用方指的那一份（同一对象），
            // 认不出再按 source+id 找第一份。
            val index = listOf(
                songs.indexOfFirst { it === song },
                songs.indexOfFirst { it.id == song.id && it.source == song.source },
            ).firstOrNull { it >= 0 }?.coerceAtLeast(0) ?: 0
            // 手动点歌是明确意图：跨平台尾部名额重置，不被预热回合吃掉
            urlResolver.resetCrossTail(keyOf(song))
            setQueue(songs, index)
    }

    /** 队列结构变更的统一落点。 */
    internal fun rebuildQueuePreservingIntent(newQueue: List<Song>, newIndex: Int) : Unit = with(host) {
            val wantPlay = desiredPlayWhenReady
            setQueue(newQueue, newIndex)
            wantPlay.takeUnless { it }?.let { pause() }
    }

    // 队列结构变更骨架：解析窗口内整队重建，否则增量改 Exo 队列 + 落盘
    internal fun applyQueueMutation(
        newQueue: List<Song>,
        newIndex: Int,
        exoAction: () -> Unit,
    ) : Unit = with(host) {
            queuePending.takeIf { it }?.let {
                rebuildQueuePreservingIntent(
                    newQueue, newIndex.coerceAtLeast(0),
                )
                return
            }
            updateState { it.copy(queue = newQueue, index = newIndex) }
            exoAction()
            persist()
    }

    // 无当前曲时加入队列即开始播（主流行为），不是只躺在队列里
    internal fun startIfQueueEmpty(snapshot: PlaybackState, song: Song): Unit? = with(host) {
            snapshot.takeIf {
                it.queue.isEmpty() || it.currentSong == null
            }?.let { play(song) }
    }

    fun playNext(song: Song) : Unit = with(host) {
            alive() ?: return
            val snapshot = _state.value
            startIfQueueEmpty(snapshot, song)?.let { return }
            val insertAt = (snapshot.index + 1).coerceIn(0, snapshot.queue.size)
            val newQueue = snapshot.queue.toMutableList().apply { add(insertAt, song) }
            songRegistry[keyOf(song)] = song
            // 不预解析下一首：投机请求是网关限流的来源之一（见 PrefetchPolicy）
            applyQueueMutation(newQueue, snapshot.index) {
                exoPlayer.takeIf { it.mediaItemCount > 0 }
                    ?.addMediaItem(insertAt, toMediaItem(insertAt, song))
            }
    }

    fun enqueue(song: Song) : Unit = with(host) {
            alive() ?: return
            val snapshot = _state.value
            startIfQueueEmpty(snapshot, song)?.let { return }
            val newQueue = snapshot.queue + song
            songRegistry[keyOf(song)] = song
            applyQueueMutation(newQueue, snapshot.index) {
                exoPlayer.takeIf { it.mediaItemCount > 0 }
                    ?.addMediaItem(
                        newQueue.lastIndex,
                        toMediaItem(newQueue.lastIndex, song),
                    )
            }
    }

    fun removeFromQueue(index: Int) : Unit = with(host) {
            alive() ?: return
            val snapshot = _state.value
            val index = index.takeIf { it in snapshot.queue.indices }
                ?: return
            snapshot.queue.takeIf { it.size == 1 }?.let {
                stop()
                return
            }
            val newQueue = snapshot.queue.toMutableList().apply { removeAt(index) }
            index.takeIf { it != snapshot.index }
                ?.let { removeNonCurrentFromQueue(snapshot, it, newQueue) }
                ?: removeCurrentFromQueue(snapshot, index, newQueue)
    }

    /** 删的不是当前曲：增量删除，播放不中断，只修正下标 */
    internal fun removeNonCurrentFromQueue(
        snapshot: PlaybackState,
        index: Int,
        newQueue: List<Song>,
    ) : Unit = with(host) {
            val newIndex = snapshot.index - (index < snapshot.index).asBit()
            applyQueueMutation(newQueue, newIndex) {
                exoPlayer.takeIf { it.mediaItemCount > index }
                    ?.removeMediaItem(index)
            }
    }

    internal fun removeCurrentFromQueue(
        snapshot: PlaybackState,
        index: Int,
        newQueue: List<Song>,
    ) : Unit = with(host) {
            val target = when {
                index < snapshot.queue.lastIndex -> index
                snapshot.playMode != PlayMode.SINGLE_LOOP -> 0
                else -> newQueue.lastIndex
            }
            queuePending.takeIf { it }?.let {
                rebuildQueuePreservingIntent(newQueue, target)
                return
            }
            val wantPlay = desiredPlayWhenReady
            updateState {
                it.copy(
                    queue = newQueue,
                    index = target,
                    currentSong = newQueue[target],
                    positionMs = 0L,
                    durationMs = newQueue[target].durationMs,
                    isCompleted = false,
                    error = null,
                    actualQuality = null,
                )
            }
            _positionMs.value = 0L
            // 整队重建而不是 removeMediaItem 当前项：Exo 自动推进到哪首受 repeat/shuffle
            // 影响不确定，重建的目标下标是确定的，懒解析走既有 warmUp 自愈。
            rebuild(newQueue, target, 0L, wantPlay)
            persist()
    }

    fun moveInQueue(from: Int, to: Int) : Unit = with(host) {
            alive() ?: return
            val snapshot = _state.value
            listOf(from, to).takeIf {
                from != to && it.all { index ->
                    index in snapshot.queue.indices
                }
            } ?: return
            val newQueue = snapshot.queue.toMutableList().apply { add(to, removeAt(from)) }
            val newIndex = when {
                from == snapshot.index -> to
                from < snapshot.index && to >= snapshot.index -> snapshot.index - 1
                from > snapshot.index && to <= snapshot.index -> snapshot.index + 1
                else -> snapshot.index
            }
            applyQueueMutation(newQueue, newIndex) {
                exoPlayer.takeIf { it.mediaItemCount > maxOf(from, to) }
                    ?.moveMediaItem(from, to)
            }
    }

    fun clearQueue() : Unit = with(host) {
            alive() ?: return
            val snapshot = _state.value
            val current = snapshot.currentSong ?: return
            snapshot.queue.takeIf { it.size > 1 } ?: return
            applyQueueMutation(listOf(current), 0) {
                trimExoQueueToCurrent()
            }
    }

    /** 先删当前曲之后的、再删之前的：当前项本身不动，播放不中断 */
    internal fun trimExoQueueToCurrent() : Unit = with(host) {
            exoPlayer.mediaItemCount.takeIf { it > 0 } ?: return
            val currentIndex = exoPlayer.currentMediaItemIndex
            currentIndex.takeIf { it + 1 < exoPlayer.mediaItemCount }
                ?.let {
                    exoPlayer.removeMediaItems(it + 1, exoPlayer.mediaItemCount)
                }
            currentIndex.takeIf { it > 0 }?.let {
                exoPlayer.removeMediaItems(0, it)
            }
    }

    fun playAt(index: Int) : Unit = with(host) {
            alive() ?: return
            val queue = _state.value.queue
            val index = index.takeIf { it in queue.indices } ?: return
            // 队列页点当前曲：toggle 暂停/继续，不从头重播
            index.takeIf {
                it == _state.value.index && _state.value.currentSong != null
            }?.let {
                toggle()
                return
            }
            queuePending.takeIf { it }?.let {
                // Exo 里还是旧队列：按新队列重建，别对旧队列 seek
                setQueue(queue, index)
                return
            }
            abandonRecoveryForManualMove()
            urlResolver.resetCrossTail(keyOf(queue[index]))
            exoPlayer.seekTo(index, 0L)
            updateState {
                it.copy(
                    index = index,
                    currentSong = queue[index],
                    positionMs = 0L,
                    durationMs = queue[index].durationMs,
                    isCompleted = false,
                    error = null,
                )
            }
            startPlayback()
            prefetchAhead()
            persist()
    }

    fun setPlayMode(mode: PlayMode) : Unit = with(host) {
            alive() ?: return
            updateState { it.copy(playMode = mode) }
            applyPlayMode(mode)
            persist()
    }

    internal fun applyPlayMode(mode: PlayMode) : Unit = with(host) {
            applyingPlayMode = true
            try {
                exoPlayer.repeatMode = when (mode) {
                    PlayMode.LIST_LOOP -> Player.REPEAT_MODE_ALL
                    PlayMode.SINGLE_LOOP -> Player.REPEAT_MODE_ONE
                    PlayMode.SHUFFLE -> Player.REPEAT_MODE_ALL
                }
                exoPlayer.shuffleModeEnabled = mode == PlayMode.SHUFFLE
            } finally {
                applyingPlayMode = false
            }
    }

    // 解析窗口内切歌：Exo 里还是旧队列，按新队列下标绕回重建
    internal fun moveInPendingQueue(offset: Int): Unit? = with(host) {
            queuePending.takeIf { it }?.let {
                val snapshot = _state.value
                snapshot.queue.takeIf { queue -> queue.size > 1 }
                    ?.let { queue ->
                        val target = (snapshot.index + offset + queue.size) %
                            queue.size
                        setQueue(queue, target)
                    }
                Unit
            }
    }

    fun next() : Unit = with(host) {
            alive() ?: return
            moveInPendingQueue(1)?.let { return }
            // 先按界面模式对齐再问 hasNext：Exo repeat 被外部改关时
            // 队尾 hasNext=false，手动下一首会成空操作（同自愈跳歌口径）
            applyPlayMode(_state.value.playMode)
            exoPlayer.hasNextMediaItem().takeIf { it } ?: return
            abandonRecoveryForManualMove()
            exoPlayer.seekToNextMediaItem()
            startPlayback()
            prefetchAhead()
    }

    fun previous() : Unit = with(host) {
            alive() ?: return
            moveInPendingQueue(-1)?.let { return }
            applyPlayMode(_state.value.playMode)
            abandonRecoveryForManualMove()
            when {
                exoPlayer.currentPosition > ExoMusicPlayer.RESTART_THRESHOLD_MS -> seekInternal(0L)
                exoPlayer.hasPreviousMediaItem() -> exoPlayer.seekToPreviousMediaItem()
                else -> seekInternal(0L)
            }
            // 同曲重播没有 transition，手动同步进度/完成态
            updateState {
                it.copy(
                    positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                    isCompleted = false,
                    error = null,
                )
            }
            startPlayback()
    }
}
