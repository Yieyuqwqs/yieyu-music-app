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
 * StreamKeeper：播放核心协作类（架构第五批拆器官）。
 * 函数体自 ExoMusicPlayer 逐字搬家，状态仍由门面持有（单一源头），
 * 本类只经 [host] 读门面状态、调门面委托，不与其它协作类直连。
 * 线程：与门面同（ExoPlayer 主线程；取链/探测在函数内既有 IO 协程）。
 */
internal class StreamKeeper(private val host: ExoMusicPlayer) {

    /** 错误链里的懒解析未就绪歌曲键（cause 可能被 Media3 再包一层，整条链都查） */
    internal fun notReadyKeyOf(error: PlaybackException?): String? = with(host) {
            generateSequence<Throwable>(error) { it.cause }
                .filterIsInstance<UrlNotReadyException>()
                .firstOrNull()
                ?.songId
    }

    internal fun handlePlaybackEnded(): Boolean = with(host) {
            alivePending() ?: return false
            val snapshot = _state.value
            val currentKey = snapshot.currentSong?.let { keyOf(it) }
            val sleepStopDue = snapshot.sleepAfterCurrent &&
                sleepTargetKey != null && sleepTargetKey == currentKey
            val action = AutoAdvancePolicy.endedAction(
                playMode = snapshot.playMode,
                queueSize = snapshot.queue.size,
                currentIndex = exoPlayer.currentMediaItemIndex
                    .takeIf { it in snapshot.queue.indices } ?: snapshot.index,
                exoNextIndex = exoPlayer.nextMediaItemIndex,
                wantPlay = desiredPlayWhenReady || exoPlayer.playWhenReady,
                sleepStopDue = sleepStopDue,
            )
            when (action) {
                AutoAdvancePolicy.EndedAction.Stop -> {
                    sleepStopDue.takeIf { it }?.let { cancelSleepTimer() }
                    return false
                }
                AutoAdvancePolicy.EndedAction.ReplayCurrent -> {
                    // ENDED 证明 Exo repeat 与界面模式分叉：先按界面模式
                    // 重新对齐，下一圈别再靠安全网兜底
                    applyPlayMode(snapshot.playMode)
                    logPlayback("ended replayCurrent mode=${snapshot.playMode.name}")
                    exoPlayer.seekToDefaultPosition()
                    startPlayback()
                    return true
                }
                is AutoAdvancePolicy.EndedAction.AdvanceTo -> {
                    applyPlayMode(snapshot.playMode)
                    val target = action.index
                    logPlayback(
                        "ended advanceTo=$target queueSize=${snapshot.queue.size} " +
                            "mode=${snapshot.playMode.name}",
                    )
                    // 不取消在飞 warmUp：它解析的正是要推进到的这首，
                    // 取消只会让 seek 后再撞一次 UrlNotReady 重走一遍
                    exoPlayer.seekTo(target, 0L)
                    // transition 会再同步一遍；先同步免得界面在曲尾多停一帧
                    updateState {
                        it.copy(
                            index = target,
                            currentSong = snapshot.queue[target],
                            positionMs = 0L,
                            durationMs = snapshot.queue[target].durationMs,
                            isCompleted = false,
                            error = null,
                            playWhenReady = true,
                        )
                    }
                    startPlayback()
                    prefetchAhead()
                    return true
                }
            }
    }

    fun retryCurrent() : Unit = with(host) {
            alive() ?: return
            val song = _state.value.currentSong ?: return
            queuePending.takeIf { it }?.let {
                // 首曲解析本就在飞：重试 = 明确要播，别再起一条解析
                resume()
                return
            }
            val gen = queueGen
            val songKey = keyOf(song)
            recoveryJob?.cancel()
            warmUpJob?.cancel()
            consecutiveFailures = 0
            fallbackTried.remove(songKey)
            urlResolver.resetCrossTail(songKey)
            // 错误重试必须绕开缓存：坏直链还躺在缓存里的话 prepare 只会再失败一次
            urlResolver.invalidate(songKey, qualityFor(song))
            desiredPlayWhenReady = true
            serviceStarter.ensureStarted(foreground = true)
            updateState {
                it.copy(error = null, isBuffering = true, playWhenReady = true, isCompleted = false)
            }
            scope.launch { retryResolve(song, songKey, gen) }
    }

    /** 播放流量计量（Loader 线程回调）：归因到实际在播的平台 */
    internal fun recordPlaybackBytes(bytes: Long) : Unit = with(host) {
            val state = _state.value
            val platformKey = state.actualSource?.apiValue
                ?: state.currentSong?.source?.apiValue
                ?: DataUsageLogic.OTHER_PLATFORM
            val saved = state.takeIf { it.dataSaverActive }?.let {
                DataUsageLogic.savedEstimate(
                    cappedBytes = bytes,
                    userQuality = it.quality,
                    cappedQuality = it.dataSaverQuality,
                )
            } ?: 0L
            dataUsage.record(
                platformKey = platformKey,
                category = DataCategory.PLAYBACK,
                bytes = bytes,
                metered = state.meteredNetwork,
                savedBytesEstimate = saved,
            )
    }

    internal fun warmUpTargetIndex(songKey: String): Int? = with(host) {
            val queue = _state.value.queue
            return AutoAdvancePolicy.warmUpTargetIndex(
                songKey = songKey,
                candidateIndices = listOf(
                    exoPlayer.currentMediaItemIndex,
                    exoPlayer.nextMediaItemIndex,
                    _state.value.index,
                ),
                keyAt = { index -> queue.getOrNull(index)?.let { keyOf(it) } },
            )
    }

    // 异步结果落地守卫：代次未过期且当前曲没被切走
    internal fun aliveCurrent(gen: Long, songKey: String): Unit? = with(host) {
            alive(gen)?.takeIf {
                _state.value.currentSong?.let { keyOf(it) } == songKey
            }
    }

    /** 缓存里没有 → 异步解析 → 重新 prepare（ExoPlayer 会重新走 DataSource.open） */
    internal suspend fun warmUpThenPrepare(songKey: String, gen: Long) : Unit = with(host) {
            warmUpKey = songKey
            alive(gen) ?: return
            val targetIndex = warmUpTargetIndex(songKey) ?: return
            val song = _state.value.queue.getOrNull(targetIndex)
                ?: songRegistry[songKey]
                ?: return
            // 目标就是正在播/正要播的这首才亮缓冲指示；只是下一首预热时
            // 别在当前曲上闪转圈
            Unit.takeIf {
                targetIndex == exoPlayer.currentMediaItemIndex ||
                    _state.value.currentSong?.let { keyOf(it) } == songKey
            }?.let {
                updateState { it.copy(isBuffering = it.playWhenReady, error = null) }
            }
            val outcome = resolveCatching(song, qualityFor(song))
            alive(gen) ?: return
            // 解析期间用户已切走（目标不再是当前/下一首）：成功不盲目
            // prepare，失败更不能拿当前歌去降档/跳歌
            val landedIndex = warmUpTargetIndex(songKey) ?: return
            val isExoCurrent = landedIndex == exoPlayer.currentMediaItemIndex
            logPlayback(
                "warmUp resolved=${outcome.cached != null} " +
                    "exoState=${exoPlayer.playbackState} target=$landedIndex " +
                    "exoCurrent=${exoPlayer.currentMediaItemIndex}",
            )
            val cached = outcome.cached ?: run {
                // 解析失败已穷尽通道链：目标已是当前曲才收尾报错/跳歌；还只是下一首且当前曲还在播就先放着，
                // 轮到它时 transition+error 会再走 warmUp/recover，不能拿正在播的当前曲陪葬。
                val playerStoppedWantPlay =
                    (exoPlayer.playbackState == Player.STATE_IDLE ||
                        exoPlayer.playbackState == Player.STATE_ENDED) &&
                        (desiredPlayWhenReady || exoPlayer.playWhenReady)
                Unit.takeIf {
                    isExoCurrent ||
                        _state.value.currentSong?.let { keyOf(it) } == songKey ||
                        playerStoppedWantPlay
                }?.let {
                    syncStateToQueueIndex(landedIndex)
                    recoverFromFailure(null, gen, resolveError = outcome.error ?: "解析失败")
                }
                return
            }
            isExoCurrent.takeIf { it }?.let {
                syncStateToQueueIndex(landedIndex)
                // 联网失败的离线兜底：file: 不进直链缓存，懒解析 peek 查不到，
                // 只 prepare 会 UrlNotReady→warmUp 打转。直接带地址重建当前曲落地。
                // 已播完才解析回来：prepare 会搅乱结束态，走推进安全网。
                // 非 IDLE 也 prepare（见 WarmUpPreparePolicy）：BUFFERING 时不
                // prepare 会卡缓冲；READY/BUFFERING 下对已 prepared 的源是无操作。
                cached.url.takeIf { url -> url.startsWith("file:") }
                    ?.let { url -> rebuildCurrent(resolvedUrl = url) }
                    ?: exoPlayer.playbackState
                        .takeIf { state -> state == Player.STATE_ENDED }
                        ?.let { handlePlaybackEnded() }
                    ?: WarmUpPreparePolicy
                        .shouldPrepare(exoPlayer.playbackState)
                        .takeIf { should -> should }
                        ?.let { runCatching { exoPlayer.prepare() } }
                return
            }
            // 目标是下一首（还没轮到）：把它的懒解析地址换成真实直链， Exo 预备下一源时不再撞 UrlNotReady，
            // 曲尾自然推进过去（与无缝确保同一手法，只换下一首、不动正在播的当前曲）。
            landedIndex.takeIf { it < exoPlayer.mediaItemCount }
                ?.let {
                    exoPlayer.replaceMediaItem(
                        it,
                        toMediaItem(it, song, resolvedUrl = cached.url),
                    )
                }
            // 播放器已经停下（上一首播完/出错停在 IDLE/ENDED）且还想播：
            // 光换地址不会自己走过去，直接推进到这首开播
            Unit.takeIf {
                exoPlayer.playbackState in
                    listOf(Player.STATE_IDLE, Player.STATE_ENDED) &&
                    (desiredPlayWhenReady || exoPlayer.playWhenReady)
            }?.let {
                exoPlayer.seekTo(landedIndex, 0L)
                syncStateToQueueIndex(landedIndex)
                startPlayback()
                prefetchAhead()
            }
    }

    internal fun syncStateToQueueIndex(index: Int) : Unit = with(host) {
            val snapshot = _state.value
            val song = snapshot.queue.getOrNull(index) ?: return
            snapshot.takeIf {
                it.index == index &&
                    it.currentSong?.let { current -> keyOf(current) } ==
                    keyOf(song)
            }?.let { return }
            updateState {
                it.copy(
                    index = index,
                    currentSong = song,
                    positionMs = 0L,
                    durationMs = song.durationMs,
                    isCompleted = false,
                    error = null,
                )
            }
    }

    internal suspend fun recoverFromFailure(
        error: PlaybackException?,
        gen: Long,
        resolveError: String? = null,
        failureMessage: String? = null,
    ) : Unit = with(host) {
            alive(gen) ?: return
            val song = _state.value.currentSong ?: return
            val songKey = keyOf(song)
            val message = failureMessage ?: error?.message ?: "播放失败"
            var lastResolveError: String? = resolveError

            // 失败前先看一眼缓存条目：清缓存之后就查不到了
            val failedEntry = urlResolver.peek(UrlResolver.keyOf(songKey, qualityFor(song)))
            val wasEncrypted = failedEntry?.encrypted == true

            tryCleartextFallback(song, songKey, failedEntry)
                .takeIf { it }?.let { return }

            // 金标原样：流失败同通道逐档降质重解析，不跨平台、不串通道；
            // 解析失败（resolveError 非空）梯子已在通道内部走完，直接收尾
            Unit.takeIf { resolveError == null }?.let {
                urlResolver.invalidate(songKey, qualityFor(song))
                var next = degradeQuality(song)
                while (next != null) {
                    urlResolver.invalidate(songKey, next)
                    updateState { it.copy(isBuffering = it.playWhenReady, error = null) }
                    val outcome = resolveCatching(song, next, force = true)
                    lastResolveError = outcome.error ?: lastResolveError
                    outcome.cached?.let { cached ->
                        aliveCurrent(gen, songKey) ?: return
                        rebuildCurrent(resolvedUrl = cached.url)
                        return
                    }
                    // 明确无链剩余档同样无链，停梯子；加密链例外继续降找明文
                    Unit.takeIf {
                        !wasEncrypted &&
                            DefinitiveResolveFailure.isDefinitive(outcome.error)
                    }?.let { next = null } ?: run { next = degradeQuality(song) }
                }
            }
            aliveCurrent(gen, songKey) ?: return
            // 降档梯子走完，这里只剩收尾：全失败不假播，跳歌或报错停下
            finishRecoveryFailure(song, message, lastResolveError, wasEncrypted)
    }

    internal fun tryCleartextFallback(
        song: Song,
        songKey: String,
        failedEntry: com.yieyu.core.player.playback.CachedUrl?,
    ): Boolean = with(host) {
            val entry = failedEntry ?: return false
            val fallbackUrl = entry.fallbackUrl
                ?.takeUnless { it == entry.url } ?: return false
            // https 拉不动就回退原始 http（旧版口径）：不看明文开关，
            // 开关只管网关接口请求，不许堵已取到的直链播放。
            fallbackTried.add(songKey).takeIf { it } ?: return false
            urlResolver.put(
                UrlResolver.keyOf(songKey, qualityFor(song)),
                entry.copy(url = fallbackUrl, fallbackUrl = null),
            )
            rebuildCurrent()
            return true
    }

    /** 自愈穷尽收尾：能跳歌就跳（连败封顶/单曲循环/暂停意图不跳），否则停下报错 */
    internal fun finishRecoveryFailure(
        song: Song,
        message: String,
        lastResolveError: String?,
        wasEncrypted: Boolean,
    ) : Unit = with(host) {
            // 加密直链是"已知原因"的失败，必须说清楚，不能只甩一句 ExoPlayer 的原始异常
            val finalMessage = when {
                wasEncrypted ->
                    "「${song.title}」拿到的是加密直链（服务端回了 ekey），解密后仍播不出。" +
                        "把音质调低一档通常能拿到明文直链。"
                // 通道明细优先于 Exo 原始异常：用户要知道断在哪条通道
                lastResolveError != null -> "「${song.title}」$lastResolveError"
                else -> message
            }

            consecutiveFailures++
            logPlaybackWarn(
                "recover exhausted platform=${song.source.name} " +
                    "consecutiveFailures=$consecutiveFailures message=$finalMessage",
            )
            val snapshot = _state.value
            val canSkip = playbackSettings.options().failurePolicy.canAutoSkip(
                consecutiveFailures = consecutiveFailures,
                queueSize = snapshot.queue.size,
                rateLimited = DefinitiveResolveFailure.isRateLimited(
                    lastResolveError ?: message,
                ),
            ) &&
                snapshot.queue.size > 1 &&
                snapshot.playMode != PlayMode.SINGLE_LOOP &&
                // 暂停意图（冷启动恢复失败等）绝不自动跳歌开播
                exoPlayer.playWhenReady
            canSkip.takeUnless { it }?.let {
                desiredPlayWhenReady = false
                exoPlayer.pause()
                updateState {
                    it.copy(
                        isBuffering = false,
                        isPlaying = false,
                        playWhenReady = false,
                        error = finalMessage,
                    )
                }
                return
            }
            updateState {
                it.copy(
                    isBuffering = false, isPlaying = false,
                    error = "「${song.title}」播放失败，已跳过（${lastResolveError ?: message}）",
                )
            }
            // 自愈跳歌也要推进到底：Exo repeat 与界面模式分叉时队尾 seekToNext 是空操作，先按界面模式对齐、
            // 没下一首就绕回队首（单曲循环已在 canSkip 排除，这里只剩列表循环/随机）
            applyPlayMode(snapshot.playMode)
            exoPlayer.hasNextMediaItem().takeIf { it }
                ?.let { exoPlayer.seekToNextMediaItem() }
                ?: exoPlayer.seekTo(0, 0L)
            // 首曲解析失败路径没 prepare 过（STATE_IDLE）：跳歌前先 prepare，
            // 否则 seek 完仍是 idle、永远不出声
            prepareIfIdle()
            startPlayback()
    }

    /** 按当前 Exo 下标/进度/意图重建队列（recover/切音质共用，不吃过期快照） */
    internal fun rebuildCurrent(resolvedUrl: String? = null) : Unit = with(host) {
            val snapshot = _state.value
            val index = exoPlayer.currentMediaItemIndex
                .takeIf { it in snapshot.queue.indices } ?: return
            rebuild(
                snapshot.queue,
                index,
                exoPlayer.currentPosition.coerceAtLeast(0L),
                exoPlayer.playWhenReady,
                currentResolvedUrl = resolvedUrl,
            )
    }

    internal fun rebuild(
        queue: List<Song>,
        index: Int,
        positionMs: Long,
        playWhenReady: Boolean,
        currentResolvedUrl: String? = null,
    ) : Unit = with(host) {
            alive() ?: return
            queue.takeIf { it.isNotEmpty() } ?: return
            val safeIndex = index.coerceIn(0, queue.lastIndex)
            queue.forEach { songRegistry[keyOf(it)] = it }
            exoPlayer.setMediaItems(
                queue.mapIndexed { i, song ->
                    toMediaItem(
                        i, song,
                        resolvedUrl = currentResolvedUrl.takeIf { i == safeIndex },
                    )
                },
                safeIndex,
                positionMs.coerceAtLeast(0L),
            )
            applyPlayMode(_state.value.playMode)
            exoPlayer.prepare()
            exoPlayer.playWhenReady = playWhenReady
            desiredPlayWhenReady = playWhenReady
            updateState { it.copy(playWhenReady = playWhenReady, index = safeIndex, currentSong = queue[safeIndex]) }
            prefetchAhead()
    }

    internal fun onTrackTransition(song: Song, reason: Int) : Unit = with(host) {
            val key = keyOf(song)
            // A-B 属于上一首：自然推进/手动切都清；单曲循环 REPEAT 是同一首，保留
            Unit.takeIf {
                reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT &&
                    abLoopKey != key
            }?.let { clearAbLoopInternal() }
            // 分析重新测这一首（响度增益保留作起点，歌间平滑过渡；
            // Integrated/假无损累积清零，否则上一首算到这一首头上）
            spectrumProcessor.resetAnalysis()
            resetTempoKeyForTransition(key, reason)
            headTrimmedKey = null
            tailTrimmedKey = null
            val repeat = reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
            waveformTargetDurationMs = song.durationMs.coerceAtLeast(0L)
            // 单曲循环重播：波形已测数据保留、只把锚点拨回 0；
            // 换了歌：丢弃上一首波形从头测（时长未知先清空，ticker 补设）
            spectrumProcessor.setWaveformTarget(
                waveformTargetDurationMs,
                anchorMs = 0L,
                reset = !repeat,
            )
            repeat.takeUnless { it }
                ?.let { _waveform.value = WaveformState.EMPTY }
            updateState {
                it.copy(
                    loudnessMeasuredLufs = null,
                    truePeakDbtp = null,
                    losslessSummary = null,
                )
            }
            handleSleepAfterCurrentTransition(key, reason)
            startTransitionFade(reason)
    }

    internal fun resetTempoKeyForTransition(key: String, reason: Int) : Unit = with(host) {
            reason.takeUnless {
                it == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
            } ?: return
            spectrumProcessor.resetTempoKey()
            val cached = tempoKeyCache.get(key)
            tempoKeyFromCacheKey = key.takeIf { cached != null }
            spectrumProcessor.setTempoKeyAccumulation(cached == null)
            chordTracker.reset()
            updateState {
                it.copy(
                    audioFeatures = cached,
                    tempoSummary = cached?.bpmSummary,
                    keySummary = cached?.keySummary,
                    chordLabel = null,
                    chordSummary = null,
                )
            }
    }

    /** 「播完本曲停」：自然推进到下一首说明时长未知没能在曲尾拦住，立刻停；手动切走说明用户改主意，定时作废不打扰。 */
    internal fun handleSleepAfterCurrentTransition(key: String, reason: Int) : Unit = with(host) {
            _state.value.sleepAfterCurrent.takeIf { it } ?: return
            // 单曲循环时长未知时曲尾窗口拦不住，REPEAT transition 就是
            // 「本曲播完」的证据：同曲也要停，否则无限循环永不睡
            Unit.takeIf {
                sleepTargetKey == key &&
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
            }?.let {
                cancelSleepTimer()
                pause()
                return
            }
            sleepTargetKey?.takeUnless { it == key } ?: return
            cancelSleepTimer()
            reason.takeIf {
                it == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
            }?.let { pause() }
    }

    /** 淡入：自然切歌/单曲循环用完整淡化时长；手动切歌封顶 1.2s，手感不拖 */
    internal fun startTransitionFade(reason: Int) : Unit = with(host) {
            val fadeMs = featureOptions.crossfadeMs
            when {
                fadeMs <= 0 -> setEnvelopeVolume(1f)
                !exoPlayer.playWhenReady -> Unit
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT ->
                    startFadeIn(fadeMs)
                else -> startFadeIn(minOf(fadeMs, ExoMusicPlayer.MANUAL_FADE_IN_CAP_MS))
            }
    }

    internal fun startFadeIn(durationMs: Int) : Unit = with(host) {
            fadeInJob?.cancel()
            durationMs.takeIf { it > 0 } ?: run {
                setEnvelopeVolume(1f)
                return
            }
            fadeInJob = scope.launch {
                val startedAt = SystemClock.elapsedRealtime()
                var done = false
                generateSequence {
                    (SystemClock.elapsedRealtime() - startedAt)
                        .takeIf { isActive && !done }
                }.forEach { elapsed ->
                    setEnvelopeVolume(
                        PlaybackFeatureMath.fadeInVolume(elapsed, durationMs),
                    )
                    done = elapsed >= durationMs
                    elapsed.takeIf { !done }
                        ?.let { delay(ExoMusicPlayer.FADE_TICK_MS) }
                }
                isActive.takeIf { it }?.let { setEnvelopeVolume(1f) }
            }
    }

    // 无缝下一首下标：队列内、Exo 已有此项、且不是当前曲（单曲循环的
    // 「下一首」就是自己，解析它纯属浪费）
    internal fun gaplessNextIndex(snapshot: PlaybackState, nextIndex: Int): Int? = with(host) {
            nextIndex.takeIf {
                it in snapshot.queue.indices &&
                    it < exoPlayer.mediaItemCount &&
                    it != exoPlayer.currentMediaItemIndex
            }
    }

    /** 无缝确保：下一首的 MediaItem 换成真实直链。 */
    internal fun ensureGaplessNext() : Unit = with(host) {
            alivePending() ?: return
            val snapshot = _state.value
            val nextIndex = gaplessNextIndex(
                snapshot, exoPlayer.nextMediaItemIndex,
            ) ?: return
            val song = snapshot.queue[nextIndex]
            val key = keyOf(song)
            Unit.takeIf {
                exoPlayer.getMediaItemAt(nextIndex)
                    .localConfiguration?.uri?.scheme.isDirectStreamScheme()
            }?.let { return }
            val now = SystemClock.elapsedRealtime()
            Unit.takeIf {
                gaplessEnsuredKey == key &&
                    now - gaplessEnsuredAtMs < ExoMusicPlayer.GAPLESS_RETRY_MS
            }?.let { return }
            gaplessEnsuredKey = key
            gaplessEnsuredAtMs = now
            val gen = queueGen
            scope.launch { swapNextToDirectStream(nextIndex, song, key, gen) }
    }

    /** 无缝直链落地：解析期间队列可能已变，下标/身份/仍是下一首都对上才换，绝不换错歌 */
    internal suspend fun swapNextToDirectStream(
        nextIndex: Int,
        song: Song,
        key: String,
        gen: Long,
    ) : Unit = with(host) {
            val resolved = resolveCatching(song, qualityFor(song)).cached ?: return
            alive(gen, queuePending) ?: return
            val live = _state.value
            val nextIndex = gaplessNextIndex(live, nextIndex)
                ?.takeIf { keyOf(live.queue[it]) == key } ?: return
            exoPlayer.getMediaItemAt(nextIndex).localConfiguration?.uri?.scheme
                .takeUnless { it.isDirectStreamScheme() } ?: return
            exoPlayer.replaceMediaItem(
                nextIndex,
                toMediaItem(nextIndex, song, resolvedUrl = resolved.url),
            )
    }

    internal fun toMediaItem(index: Int, song: Song, resolvedUrl: String? = null): MediaItem = with(host) {
            val current = _state.value.index
            val queueSize = _state.value.queue.size
            // 会话元数据一次喂全：Android 13+ 媒体面板/锁屏/蓝牙只认 MediaSession 报的这一份。
            val artworkUri = artworkUriFor(song.coverUrl)
            val metadata = MediaMetadata.Builder()
                .setTitle(song.title)
                .setDisplayTitle(song.title)
                .setArtist(song.artist)
                .setAlbumArtist(song.artist)
                .setSubtitle(song.artist)
                .setAlbumTitle(song.album)
                .setArtworkUri(artworkUri)
                .setDurationMs(song.durationMs.takeIf { it > 0L })
                .setTrackNumber(index + 1)
                .setTotalTrackCount(queueSize.takeIf { it > index })
                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                .setIsBrowsable(false)
                .setIsPlayable(true)
            // 封面走文件管道不走 Binder 字节：命中缓存时 artworkUri 已是缓存原图的 content
            // URI（见 artworkUriFor），通知/锁屏/系统面板按 URI 读全尺寸原图。
            index.takeIf {
                it == current.coerceAtLeast(0) &&
                    artworkUri?.scheme != "content"
            }?.let {
                artworkCache.peek(song.coverUrl, ExoMusicPlayer.MAX_EMBEDDED_ARTWORK_BYTES)
                    ?.let { bytes ->
                        metadata.setArtworkData(
                            bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER,
                        )
                    }
            }
            return MediaItem.Builder()
                .setMediaId("$index|${song.source.name}|${song.id}")
                .setUri(
                    Uri.parse(
                        resolvedUrl
                            // 本地文件直通 SAF Uri：切到本地曲零解析零等待，
                            // 不走 yieyu:// 懒解析再等 UrlNotReady→warmUp 一圈
                            ?: song.localUriString()
                            ?: (ExoMusicPlayer.MEDIA_URI_PREFIX + song.source.name + "/" + Uri.encode(song.id)),
                    ),
                )
                .setMediaMetadata(metadata.build())
                .build()
    }

    internal fun warmArtwork() : Unit = with(host) {
            val current = exoPlayer.currentMediaItemIndex
            val count = exoPlayer.mediaItemCount
            Unit.takeIf { current >= 0 && count > 0 } ?: return
            // 队尾自动推进绕回队首：预热窗口同样绕回，否则绕回那首
            // 封面没落盘、切过去通知先空一帧（与 toMediaItem 同口径）
            (0..ExoMusicPlayer.ARTWORK_AHEAD).map { (current + it) % count }.distinct()
                .forEach { index ->
                    val item = exoPlayer.getMediaItemAt(index)
                    // 已是文件 content URI 的管道已通；已落盘/在飞的也不重复取
                    item.mediaMetadata.artworkUri?.toString()
                        ?.takeIf { it.startsWith("http") }
                        ?.takeIf { artworkCache.peekFile(it) == null }
                        ?.takeIf { artworkInFlight.add(it) }
                        ?.let { url ->
                            val gen = queueGen
                            scope.launch {
                                fetchArtworkAsync(index, item, url, gen)
                            }
                        }
                }
    }

    internal suspend fun fetchArtworkAsync(index: Int, item: MediaItem, url: String, gen: Long) : Unit = with(host) {
            try {
                val file = artworkCache.ensureFile(url, artworkSource) ?: return
                alive(gen) ?: return
                val index = index.takeIf {
                    it != exoPlayer.currentMediaItemIndex &&
                        it < exoPlayer.mediaItemCount
                } ?: return
                val live = exoPlayer.getMediaItemAt(index)
                    .takeIf { it.mediaId == item.mediaId }
                    ?.takeIf {
                        it.mediaMetadata.artworkUri?.scheme != "content"
                    } ?: return
                // 原图落盘后把 artworkUri 换成文件 content URI：字节不进 MediaItem/Binder，
                // 显示方按 URI 读全尺寸原图。
                val uri = artworkFileUri(file) ?: return
                val metadata = live.mediaMetadata.buildUpon()
                    .setArtworkUri(uri)
                    .setArtworkData(null, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .build()
                exoPlayer.replaceMediaItem(index, live.buildUpon().setMediaMetadata(metadata).build())
            } finally {
                artworkInFlight.remove(url)
            }
    }

    internal fun artworkUriFor(coverUrl: String?): Uri? = with(host) {
            val url = coverUrl?.takeIf { it.isNotBlank() } ?: return null
            // 本地封面本就是 file URI；远程命中缓存给文件 URI，没命中给原图 URL
            return url.takeIf { it.startsWith("http") }
                ?.let { artworkCache.peekFile(it) }
                ?.let { artworkFileUri(it) }
                ?: Uri.parse(url)
    }

    internal fun artworkFileUri(file: java.io.File): Uri? = with(host) {
        runCatching {
            FileProvider.getUriForFile(
                appContext,
                appContext.packageName + ".fileprovider",
                file,
            ).also { uri ->
                // 锁屏/系统媒体面板在 SystemUI 进程读图：显式授权读，
                // 否则 content URI 对外是打不开的空管道
                runCatching {
                    appContext.grantUriPermission(
                        "com.android.systemui",
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
        }.getOrNull()
    }
}
