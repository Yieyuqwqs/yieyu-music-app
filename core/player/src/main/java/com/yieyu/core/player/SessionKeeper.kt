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
 * SessionKeeper：播放核心协作类（架构第五批拆器官）。
 * 函数体自 ExoMusicPlayer 逐字搬家，状态仍由门面持有（单一源头），
 * 本类只经 [host] 读门面状态、调门面委托，不与其它协作类直连。
 * 线程：与门面同（ExoPlayer 主线程；取链/探测在函数内既有 IO 协程）。
 */
internal class SessionKeeper(private val host: ExoMusicPlayer) {

    internal fun applyPlayIntent(playWhenReady: Boolean) : Unit = with(host) {
            desiredPlayWhenReady = playWhenReady
            playWhenReady.takeIf { it }
                ?.let { interruptionController.onUserPlay() }
                ?: run {
                    interruptionPausedWithIntent = false
                    interruptionController.onUserPause()
                }
    }

    internal fun applyAudioFocusBehavior() : Unit = with(host) {
            alive() ?: return
            val options = playbackSettings.options()
            interruptionController.onSettingsChanged(
                options.audioFocus, options.pauseOnNoisy, options.duckVolumePercent,
            )
    }

    /** 声音打断策略：持久化 + 立即生效，不用等下一次起播 */
    fun setAudioFocusBehavior(
        behavior: AudioFocusBehavior,
        pauseOnNoisy: Boolean,
        duckVolumePercent: Int,
    ) : Unit = with(host) {
            alive() ?: return
            persistFeatureOptions {
                it.copy(
                    audioFocus = behavior,
                    pauseOnNoisy = pauseOnNoisy,
                    duckVolumePercent = duckVolumePercent,
                )
            }
            interruptionController.onSettingsChanged(
                behavior, pauseOnNoisy, featureOptions.duckVolumePercent,
            )
    }

    /** 计费网络变化只影响之后解析的歌：封顶档位真变了才刷新下一首 */
    internal suspend fun observeMeteredNetwork() : Unit = with(host) {
            meteredNetworkMonitor.metered.collect { incoming ->
                val metered = incoming.takeUnless { it == meteredNetwork }
                    ?: return@collect
                val wasEffective = featureOptions.effectiveQuality(quality, meteredNetwork)
                meteredNetwork = metered
                updateState { it.copy(meteredNetwork = metered) }
                featureOptions.effectiveQuality(quality, metered)
                    .takeIf { it != wasEffective }
                    ?.let { onDataSaverCapChanged() }
            }
    }

    fun setCarLyricMode(mode: CarLyricMode) : Unit = with(host) {
            alive() ?: return
            persistFeatureOptions { it.copy(carLyricMode = mode) }
            sessionPlayer.setMode(mode)
            updateState { it.copy(carLyricMode = mode) }
    }

    fun setCarLyricLine(line: String?, songKey: String?) : Unit = with(host) {
            alive() ?: return
            sessionPlayer.setLyricLine(line, songKey)
    }

    fun setIslandLyric(json: String?, songKey: String?) : Unit = with(host) {
            alive() ?: return
            sessionPlayer.setIslandLyric(json, songKey)
    }

    fun setDataSaver(enabled: Boolean, quality: AudioQuality) : Unit = with(host) {
            alive() ?: return
            val wasEffective = featureOptions.effectiveQuality(this.quality, meteredNetwork)
            persistFeatureOptions { it.copy(dataSaverEnabled = enabled, dataSaverQuality = quality) }
            updateState {
                it.copy(
                    dataSaverEnabled = featureOptions.dataSaverEnabled,
                    dataSaverQuality = featureOptions.dataSaverQuality,
                )
            }
            // 比较封顶后的实际档位：封顶中改上限（128k→320k）也要刷新下一首
            featureOptions.effectiveQuality(this.quality, meteredNetwork)
                .takeIf { it != wasEffective }
                ?.let { onDataSaverCapChanged() }
    }

    internal fun onDataSaverCapChanged() : Unit = with(host) {
            gaplessEnsuredKey = null
            gaplessEnsuredAtMs = 0L
            val snapshot = _state.value
            val nextIndex = exoPlayer.nextMediaItemIndex
            val nextIsDirectStream = !queuePending &&
                nextIndex in snapshot.queue.indices &&
                nextIndex != exoPlayer.currentMediaItemIndex &&
                nextIndex < exoPlayer.mediaItemCount &&
                exoPlayer.getMediaItemAt(nextIndex).localConfiguration?.uri?.scheme
                    .isDirectStreamScheme()
            nextIsDirectStream.takeIf { it }?.let {
                exoPlayer.replaceMediaItem(
                    nextIndex,
                    toMediaItem(nextIndex, snapshot.queue[nextIndex]),
                )
            }
            prefetchAhead()
    }

    fun setSleepTimer(minutes: Int?, stopAfterCurrent: Boolean) : Unit = with(host) {
            alive() ?: return
            sleepJob?.cancel()
            sleepJob = null
            sleepTargetKey = null
            when {
                stopAfterCurrent -> {
                    sleepTargetKey = _state.value.currentSong?.let { keyOf(it) }
                    updateState { it.copy(sleepAfterCurrent = true, sleepRemainingMs = null) }
                }
                minutes != null && minutes > 0 -> {
                    val deadline = SystemClock.elapsedRealtime() + minutes * 60_000L
                    updateState {
                        it.copy(sleepAfterCurrent = false, sleepRemainingMs = minutes * 60_000L)
                    }
                    sleepJob = scope.launch { runSleepCountdown(deadline) }
                }
                else -> updateState { it.copy(sleepAfterCurrent = false, sleepRemainingMs = null) }
            }
    }

    /** 定时倒数：每秒刷新剩余；到时暂停（不是 stop，清队列太狠，睡前听的歌醒来还在） */
    internal suspend fun runSleepCountdown(deadlineMs: Long) : Unit = with(host) {
            val context = currentCoroutineContext()
            generateSequence {
                (deadlineMs - SystemClock.elapsedRealtime())
                    .takeIf { context.isActive && it > 0L }
            }.forEach { remaining ->
                updateState { it.copy(sleepRemainingMs = remaining) }
                delay(minOf(1_000L, remaining))
            }
            currentCoroutineContext().isActive.takeIf { it } ?: return
            alive() ?: return
            updateState { it.copy(sleepRemainingMs = null, sleepAfterCurrent = false) }
            pause()
    }

    fun cancelSleepTimer() : Unit = with(host) {
            sleepJob?.cancel()
            sleepJob = null
            sleepTargetKey = null
            updateState { it.copy(sleepAfterCurrent = false, sleepRemainingMs = null) }
    }

    internal fun startPlaybackService() : Unit = with(host) {
            // 统一走 PlaybackServiceStarter（幂等，服务已活时直接返回）
            serviceStarter.ensureStarted()
    }

    internal fun persist() : Unit = with(host) {
            val snapshot = _state.value
            alive() ?: return
            snapshot.queue.takeIf { it.isNotEmpty() } ?: return
            val position = listOf(
                exoPlayer.currentPosition.coerceAtLeast(0L),
                snapshot.positionMs,
            )[(queuePending ||
                exoPlayer.playbackState == Player.STATE_IDLE).asBit()]
            val toSave = PlaybackSnapshot(
                queue = snapshot.queue,
                index = snapshot.index.coerceIn(0, snapshot.queue.lastIndex),
                positionMs = position,
                playMode = snapshot.playMode,
                quality = snapshot.quality,
                gain = snapshot.gain.finiteOr(1f),
                // 意图而非瞬时状态：临时打断暂停中被杀，重启按「在播」处理
                wasPlaying = snapshot.playWhenReady,
            )
            // 队列引用没变 = 盘上已有完整队列，只更新进度字段，
            // 不为每 5 秒的进度落盘重新编码整条队列
            enqueuePersist(
                ExoMusicPlayer.PersistOp.Save(toSave, progressOnly = lastSavedQueue === snapshot.queue),
            )
    }

    /** stop 清盘与保存共用一条串行队列，后到的操作覆盖先到的 */
    internal fun enqueuePersist(op: ExoMusicPlayer.PersistOp) : Unit = with(host) {
            synchronized(this) {
                pendingPersist = op
                persistRunning.takeUnless { it } ?: return
                persistRunning = true
            }
            scope.launch { drainPersistQueue() }
    }

    /** 串行消费落盘队列：取走待办与关运行标记同锁，后到的操作覆盖先到的 */
    internal suspend fun drainPersistQueue() : Unit = with(host) {
            generateSequence {
                synchronized(this) {
                    val value = pendingPersist
                    pendingPersist = null
                    persistRunning = value != null
                    value
                }
            }.forEach { next ->
                try {
                    applyPersistOp(next)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 落盘失败不影响播放；下一次状态变化会再试。
                    // 完整保存失败时作废快写资格，下次必须整队重写
                    lastSavedQueue = null
                }
            }
    }

    internal suspend fun applyPersistOp(op: ExoMusicPlayer.PersistOp) : Unit = with(host) {
            when (op) {
                is ExoMusicPlayer.PersistOp.Save -> {
                    op.takeIf { it.progressOnly }
                        ?.let { store.saveProgress(it.snapshot) }
                        ?: run {
                            store.save(op.snapshot)
                            lastSavedQueue = op.snapshot.queue
                        }
                }
                ExoMusicPlayer.PersistOp.Clear -> {
                    store.clear()
                    lastSavedQueue = null
                }
            }
    }

    internal suspend fun restore() : Unit = with(host) {
            val gen = queueGen
            val snapshot = try {
                store.load()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return
            // 冷启动后用户已先行点歌/暂停：恢复让路，绝不覆盖用户队列或掐掉正在播的歌
            alive(gen) ?: return
            snapshot.queue.takeIf { it.isNotEmpty() } ?: return
            userTouched.takeUnless { it } ?: return
            _state.value.queue.takeIf { it.isEmpty() } ?: return

            quality = snapshot.quality
            // 主增益以音效偏好为准；偏好里没存过（老版本升级）才从快照迁移。必须 clamp：持久化里若残留 0（历史上允许过，
            // 或被别处写脏），增益器会把每个样本乘成 0 → 完全静音但进度照走。NaN 同理。
            val safeGain = effectOptions.masterGain?.let { masterGain }
                ?: (snapshot.gain.finiteOr(1f)).coerceIn(
                    SpectrumAudioProcessor.MIN_GAIN,
                    SpectrumAudioProcessor.MAX_GAIN,
                ).also { migrated ->
                    persistEffectOptions { it.copy(masterGain = migrated) }
                }
            masterGain = safeGain
            applyGainChain()
            applyPlayMode(snapshot.playMode)
            applyPlaybackParameters()
            snapshot.queue.forEach { songRegistry[keyOf(it)] = it }
            val index = snapshot.index.coerceIn(0, snapshot.queue.lastIndex)
            val current = snapshot.queue[index]
            // 进度已在 PlaybackStore.load 里钳制（含曲尾留白，防 prepare 即切歌）
            val position = snapshot.positionMs

            _state.value = PlaybackState(
                queue = snapshot.queue,
                index = index,
                currentSong = current,
                positionMs = position,
                durationMs = current.durationMs,
                playMode = snapshot.playMode,
                quality = snapshot.quality,
                gain = safeGain,
                speed = featureOptions.speed,
                pitchSemitones = featureOptions.pitchSemitones,
                hqStretch = featureOptions.hqStretch,
                crossfadeMs = featureOptions.crossfadeMs,
                gaplessEnabled = featureOptions.gaplessEnabled,
                loudnessEnabled = featureOptions.loudnessEnabled,
                loudnessTargetDb = featureOptions.loudnessTargetDb,
                vocalMode = effectOptions.vocalMode,
                vocalStrength = effectOptions.vocalStrength,
                multibandEnabled = effectOptions.multibandEnabled,
                multibandPreset = effectOptions.multibandPreset,
                multibandGainDb = effectOptions.multibandGainDb,
                multibandThresholdDb = effectOptions.multibandThresholdDb,
                multibandRatio = effectOptions.multibandRatio,
                multibandExciter = effectOptions.multibandExciter,
                expanderEnabled = effectOptions.expanderEnabled,
                expanderMode = effectOptions.expanderMode,
                expanderThresholdDb = effectOptions.expanderThresholdDb,
                expanderRatio = effectOptions.expanderRatio,
                expanderAttackMs = effectOptions.expanderAttackMs,
                expanderReleaseMs = effectOptions.expanderReleaseMs,
                airEnabled = effectOptions.airEnabled,
                airAmount = effectOptions.airAmount,
                roomEqEnabled = effectOptions.roomEqEnabled,
                roomEqProfileName = effectOptions.roomEqProfileName,
                roomEqStrength = effectOptions.roomEqStrength,
                irSourceKind = effectOptions.irSourceKind,
                irLabel = irLabelOf(effectOptions),
                headphoneEqEnabled = effectOptions.headphoneEqEnabled,
                headphoneProfile = effectOptions.headphoneProfile,
                headphoneStrength = effectOptions.headphoneStrength,
                crossfeedStrength = effectOptions.crossfeedStrength,
                orbit8dEnabled = effectOptions.orbit8dEnabled,
                orbit8dSpeedHz = effectOptions.orbit8dSpeedHz,
                orbit8dStrength = effectOptions.orbit8dStrength,
                spatialEnabled = spatialState.enabled,
                spatialX = spatialState.x,
                spatialY = spatialState.y,
                headTrackingEnabled = headTrackingOn,
                headTrackingAvailable = headTracker.available,
                headTrackingSensitivity = headTrackingSensitivity,
                personalHrtfEnabled = effectOptions.personalHrtfEnabled,
                personalHrtfAbPersonal = effectOptions.personalHrtfAbPersonal,
                personalHrtfHeadCircumferenceCm =
                    effectOptions.personalHrtfHeadCircumferenceCm,
                personalHrtfEarHeightMm = effectOptions.personalHrtfEarHeightMm,
                personalHrtfEarWidthMm = effectOptions.personalHrtfEarWidthMm,
                declipEnabled = effectOptions.declipEnabled,
                declipStrength = effectOptions.declipStrength,
                denoiseEnabled = effectOptions.denoiseEnabled,
                denoiseStrength = effectOptions.denoiseStrength,
                silenceTrimEnabled = featureOptions.silenceTrimEnabled,
                hrtfEnabled = _state.value.hrtfEnabled,
                hrtfPendingRestore = _state.value.hrtfPendingRestore,
                carLyricMode = featureOptions.carLyricMode,
                dataSaverEnabled = featureOptions.dataSaverEnabled,
                dataSaverQuality = featureOptions.dataSaverQuality,
                meteredNetwork = meteredNetwork,
                channelBalance = effectOptions.channelBalance,
                monoMode = MonoMode.fromOrdinal(effectOptions.monoMode),
                podcastMode = featureOptions.podcastMode,
                podcastSkipSilence = featureOptions.podcastSkipSilence,
            )
            _positionMs.value = position
            refreshPodcastStateForCurrent()

            // 冷启动解析走全候选序列（原平台→离线→跨平台尾部），序列结果回来再判定自动播放，
            // 不许失败直接 return 把「开了启动自动播放」吞掉
            val outcome = resolveCatching(current, qualityFor(current))
            val resolved = outcome.cached
            alive(gen) ?: return
            userTouched.takeUnless { it } ?: return
            exoPlayer.setMediaItems(
                snapshot.queue.mapIndexed { i, song ->
                    toMediaItem(
                        i, song,
                        // 离线兜底 file: 不进直链缓存，地址直接带上，
                        // 否则 prepare 后懒解析 peek 未命中打转
                        resolvedUrl = resolved?.url.takeIf { i == index },
                    )
                },
                index,
                position,
            )
            resolved ?: run {
                logPlaybackWarn("restore resolve failed error=${outcome.error}")
                // 地址拿不到就不 prepare：避免未按播放就进 recover 跳歌/出声。
                // 用户点播放时 resume 会 prepare 重走懒解析。
                updateState {
                    it.copy(
                        error = "恢复播放地址失败：${outcome.error ?: "解析失败"}，点播放重试",
                        isBuffering = false,
                        isPlaying = false,
                        playWhenReady = false,
                    )
                }
                return
            }
            exoPlayer.prepare()
            // 「启动后自动播放」开了就播（2026-12-14 夜雨拍板，
            // 不再要求被杀时在播）；没开才暂停态恢复。
            val autoPlay = PlaybackRestore.shouldAutoPlay(
                autoPlayOnStart = playbackSettings.options().autoPlayOnStart,
            )
            desiredPlayWhenReady = autoPlay
            exoPlayer.playWhenReady = autoPlay
            autoPlay.takeIf { it }
                ?.let { serviceStarter.ensureStarted(foreground = true) }
            updateState {
                it.copy(
                    playWhenReady = autoPlay,
                    isBuffering = autoPlay,
                    // 跨平台兜底回来如实标注，不冒充原平台
                    actualQuality = resolved.actualQuality,
                    actualSource = resolved.actualSource,
                    sourceSwitchNote = resolved.sourceSwitchNote,
                )
            }
            prefetchAhead()
            warmArtwork()
    }
}
