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
}
