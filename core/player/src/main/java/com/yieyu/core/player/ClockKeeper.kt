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
 * ClockKeeper：播放核心协作类（架构第五批拆器官）。
 * 函数体自 ExoMusicPlayer 逐字搬家，状态仍由门面持有（单一源头），
 * 本类只经 [host] 读门面状态、调门面委托，不与其它协作类直连。
 * 线程：与门面同（ExoPlayer 主线程；取链/探测在函数内既有 IO 协程）。
 */
internal class ClockKeeper(private val host: ExoMusicPlayer) {

    internal fun seekInternal(targetMs: Long, resetAnalysis: Boolean = true) : Unit = with(host) {
            val duration = waveformTargetDurationMs.takeIf { it > 0L }
                ?: exoPlayer.duration.takeIf { it > 0L }
                ?: _state.value.durationMs
            duration.takeIf { it > 0L }?.let {
                waveformTargetDurationMs = it
                spectrumProcessor.setWaveformTarget(it, targetMs)
            }
            resetAnalysis.takeIf { it }
                ?.let { spectrumProcessor.resetAnalysis() }
            exoPlayer.seekTo(targetMs)
    }

    fun seekTo(positionMs: Long) : Unit = with(host) {
            alive() ?: return
            queuePending.takeIf { it }?.let {
                pendingSeekMs = positionMs.coerceAtLeast(0L)
                updateState { it.copy(positionMs = pendingSeekMs ?: 0L, isCompleted = false) }
                return
            }
            val duration = exoPlayer.duration.takeIf { it > 0L }
            val target = duration?.let { positionMs.coerceIn(0L, it) }
                ?: positionMs.coerceAtLeast(0L)
            seekInternal(target)
            // seek 后包络按新位置重算：跳出淡出区立刻满音量，跳进淡出区按剩余给
            fadeInJob?.cancel()
            val fadeMs = featureOptions.crossfadeMs
            setEnvelopeVolume(
                duration?.takeIf { fadeMs > 0 }?.let {
                    PlaybackFeatureMath.fadeOutVolume(it - target, fadeMs)
                } ?: 1f,
            )
            updateState { it.copy(positionMs = target, isCompleted = false) }
            // 暂停态拖动也要落盘，杀进程不丢进度
            persist()
    }

    fun seekToChapter(startMs: Long) = with(host) {
        seekTo(startMs)
    }

    fun setAbLoopA() : Unit = with(host) {
            alive() ?: return
            val song = _state.value.currentSong ?: return
            val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
            abLoopKey = keyOf(song)
            updateState {
                it.copy(
                    abLoopA = pos,
                    // 旧 B 不晚于新 A 就作废，避免设出 B<=A 的死循环区间
                    abLoopB = it.abLoopB?.takeIf { b -> b > pos + ExoMusicPlayer.AB_MIN_SPAN_MS },
                )
            }
    }

    fun setAbLoopB() : Unit = with(host) {
            alive() ?: return
            val song = _state.value.currentSong ?: return
            val a = _state.value.abLoopA ?: return
            abLoopKey.takeIf { it == keyOf(song) } ?: return
            val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
            pos.takeIf { it > a + ExoMusicPlayer.AB_MIN_SPAN_MS } ?: return
            updateState { it.copy(abLoopB = pos) }
    }

    fun clearAbLoop() = with(host) {
        clearAbLoopInternal()
    }

    internal fun clearAbLoopInternal() : Unit = with(host) {
            abLoopKey = null
            _state.value.takeIf {
                it.abLoopA != null || it.abLoopB != null
            }?.let {
                updateState { state ->
                    state.copy(abLoopA = null, abLoopB = null)
                }
            }
    }

    /** A-B 循环：自然越过 B 点才跳回（手动 seek 到 B 之后不拽回来）。true = 本 tick 收工 */
    internal fun tryAbLoop(
        snapshot: PlaybackState,
        songKey: String?,
        positionMs: Long,
        playing: Boolean,
    ): Boolean = with(host) {
            val abA = snapshot.abLoopA ?: return false
            val abB = snapshot.abLoopB
                ?.takeIf { playing && abLoopKey == songKey }
                ?.takeIf { positionMs in it..it + ExoMusicPlayer.AB_TRIGGER_WINDOW_MS }
                ?: return false
            seekInternal(abA, resetAnalysis = false)
            _positionMs.value = abA
            return true
    }

    internal suspend fun progressTicker() : Unit = with(host) {
            // 单调调度：按绝对时刻排下一 tick。旧实现 delay(250) 在工作之后，
            // 周期 = 250 + 工作时长，采样相位持续漂移，UI 外推锚点跟着抖。
            var nextTickAt = SystemClock.elapsedRealtime()
            val context = currentCoroutineContext()
            generateSequence { Unit.takeIf { context.isActive } }
                .forEach {
                    tickProgress()
                    // 没歌时降到 1s 醒一次（tick 本来就早退）；有歌保持 250ms，
                    // 后台播放的定时停/淡出/无缝/卡死检测都靠这个节拍，不能停
                    nextTickAt += ExoMusicPlayer.PROGRESS_INTERVAL_MS
                        .takeIf { _state.value.currentSong != null } ?: 1_000L
                    val waitMs = nextTickAt - SystemClock.elapsedRealtime()
                    waitMs.takeIf { wait -> wait > 0L }
                        ?.let { wait -> delay(wait) }
                        ?: run {
                            // 已落后（主线程卡顿）：重新对齐，不连发补 tick
                            nextTickAt = SystemClock.elapsedRealtime()
                        }
                }
    }

    internal fun tickProgress() : Unit = with(host) {
            alivePending() ?: return
            exoPlayer.mediaItemCount.takeIf { it > 0 } ?: return
            val position = exoPlayer.currentPosition.coerceAtLeast(0L)
            val duration = exoPlayer.duration.takeIf { d -> d > 0L } ?: _state.value.durationMs
            // 逐 tick 只写独立进度流：收集 state 的整页不再跟着进度重组。
            // 暂停态也同步（通知栏 seek 后 UI 不能停在旧位置）。
            position.takeUnless { it == _positionMs.value }
                ?.let { _positionMs.value = it }
            // duration 是事件级数据（拿到真实时长才变），变了才进 state；
            // 顺带把事件级 positionMs 快照刷新到当前值，避免快照长期过期。
            duration.takeUnless { it == _state.value.durationMs }
                ?.let {
                    updateState { state ->
                        state.copy(positionMs = position, durationMs = it)
                    }
                }
            featureTicker(position, duration)
            stuckAtEndTicker()
            persistProgressIfDue()
    }

    internal fun stuckAtEndTicker() : Unit = with(host) {
            val snapshot = _state.value
            val currentKey = snapshot.currentSong?.let { keyOf(it) }
            val identity = "${exoPlayer.currentMediaItemIndex}|$currentKey"
            val nowMs = SystemClock.elapsedRealtime()
            // 贴尾的换了歌/下标就重新计时：上一首的卡死时长不能算到下一首头上
            val sinceMs = stuckAtEndSinceMs.takeIf { stuckAtEndIdentity == identity }
                ?: nowMs.also {
                    stuckAtEndIdentity = identity
                    stuckAtEndSinceMs = it
                }
            val sleepStopDue = snapshot.sleepAfterCurrent &&
                sleepTargetKey != null && sleepTargetKey == currentKey
            val action = AutoAdvancePolicy.stuckAtEndAction(
                playMode = snapshot.playMode,
                queueSize = snapshot.queue.size,
                currentIndex = exoPlayer.currentMediaItemIndex
                    .takeIf { it in snapshot.queue.indices } ?: snapshot.index,
                exoNextIndex = exoPlayer.nextMediaItemIndex,
                // 只认 Exo 的 playWhenReady：打断暂停保留意图时它为 false，
                // 那种停不是卡死，推进会跟打断策略打架
                wantPlay = exoPlayer.playWhenReady,
                sleepStopDue = sleepStopDue,
                positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                durationMs = exoPlayer.duration.takeIf { it > 0L } ?: snapshot.durationMs,
                playbackState = exoPlayer.playbackState,
                isPlaying = exoPlayer.isPlaying,
                suppressed = exoPlayer.playbackSuppressionReason !=
                    Player.PLAYBACK_SUPPRESSION_REASON_NONE,
                stuckForMs = nowMs - sinceMs,
            )
            when (action) {
                // 不是卡死或宽限未到：候选条件一断，计时必须清零重来，否则曲中多次短暂停顿会攒够宽限误推进。用位置/播放态复核候选是否还成立，
                // 成立才保留计时等宽限。
                null -> {
                    val stillCandidate = AutoAdvancePolicy.isStuckCandidate(
                        wantPlay = exoPlayer.playWhenReady,
                        isPlaying = exoPlayer.isPlaying,
                        suppressed = exoPlayer.playbackSuppressionReason !=
                            Player.PLAYBACK_SUPPRESSION_REASON_NONE,
                        positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                        durationMs = exoPlayer.duration.takeIf { it > 0L }
                            ?: snapshot.durationMs,
                        playbackState = exoPlayer.playbackState,
                    )
                    stillCandidate.takeUnless { it }
                        ?.let { stuckAtEndIdentity = null }
                }
                AutoAdvancePolicy.EndedAction.Stop -> {
                    stuckAtEndIdentity = null
                    // 「播完本曲停」贴尾卡死：featureTicker 的曲尾暂停
                    // 只在 playing 时触发，这里补上停的动作
                    sleepStopDue.takeIf { it }?.let {
                        cancelSleepTimer()
                        pause()
                    }
                }
                else -> {
                    stuckAtEndIdentity = null
                    logPlayback(
                        "stuckAtEnd advance state=${exoPlayer.playbackState} " +
                            "positionMs=${exoPlayer.currentPosition} " +
                            "durationMs=${exoPlayer.duration}",
                    )
                    handlePlaybackEnded()
                }
            }
    }

    /** 播放/缓冲中按间隔落盘进度，进程被杀最多丢一个间隔 */
    internal fun persistProgressIfDue() : Unit = with(host) {
            Unit.takeIf {
                exoPlayer.isPlaying ||
                    exoPlayer.playbackState == Player.STATE_BUFFERING
            } ?: return
            val now = SystemClock.elapsedRealtime()
            now.takeIf { it - lastPersistMs >= ExoMusicPlayer.PERSIST_INTERVAL_MS }
                ?: return
            lastPersistMs = now
            persist()
    }
}
