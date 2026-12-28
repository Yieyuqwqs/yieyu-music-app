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
 * ChainRunner：播放核心协作类（架构第五批拆器官）。
 * 函数体自 ExoMusicPlayer 逐字搬家，状态仍由门面持有（单一源头），
 * 本类只经 [host] 读门面状态、调门面委托，不与其它协作类直连。
 * 线程：与门面同（ExoPlayer 主线程；取链/探测在函数内既有 IO 协程）。
 */
internal class ChainRunner(private val host: ExoMusicPlayer) {

    internal fun immediateFirstUrl(song: Song): ExoMusicPlayer.CachedUrlRef? = with(host) {
            song.takeIf { it.isLocalFile() }?.let { local ->
                // 与旧解析路径同口径：本地文件实际音质即所选档位，如实标注
                local.localUriString()?.also {
                    updateState {
                        it.copy(
                            actualQuality = qualityFor(local),
                            actualSource = local.source,
                        )
                    }
                }?.let { ExoMusicPlayer.CachedUrlRef(it) }
            } ?: urlResolver.peek(
                UrlResolver.keyOf(keyOf(song), qualityFor(song)),
            )?.also { hit ->
                updateState {
                    it.copy(
                        actualQuality = hit.actualQuality,
                        actualSource = hit.actualSource,
                        sourceSwitchNote = hit.sourceSwitchNote,
                    )
                }
            }?.let { ExoMusicPlayer.CachedUrlRef(it.url) }
    }

    internal suspend fun resolveCatching(
        song: Song,
        quality: AudioQuality,
        force: Boolean = false,
        resumeAfter: ResolveAttempt? = null,
    ): ExoMusicPlayer.ResolveOutcome = with(host) {
        try {
            val resolved = urlResolver.resolve(
                song, quality, force = force, resumeAfter = resumeAfter,
            )
            ExoMusicPlayer.ResolveOutcome(resolved.also { cached ->
                _state.value.currentSong
                    ?.takeIf { keyOf(it) == keyOf(song) }
                    ?.let {
                        updateState {
                            it.copy(
                                actualQuality = cached.actualQuality,
                                actualSource = cached.actualSource,
                                sourceSwitchNote = cached.sourceSwitchNote,
                            )
                        }
                    }
            }, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: Throwable) {
            // 失败原因既进日志（脱敏）也原样带回调用方进 UI：通道链已汇总各通道原因/超时，真机上必须看得见、能重试，
            // 不能只剩「播放失败」四个字（2026-12-12 真机反馈）。
            logPlaybackWarn(
                "resolveCatching fail platform=${song.source.name} " +
                    "quality=${quality.name} force=$force " +
                    "error=${e.javaClass.simpleName}: ${e.message}",
            )
            ExoMusicPlayer.ResolveOutcome(null, e.message ?: "解析失败（${e.javaClass.simpleName}）")
        }

        internal data class ExoMusicPlayer.CachedUrlRef(val url: String)
    }

    /** 列表可见投机预解析（搜索结果等）：只前 1~2 首、计费/省流量口径见 [PrefetchPolicy]。 */
    fun prefetchCandidates(songs: List<Song>) : Unit = with(host) {
            alive() ?: return
            val selected = songs.takeIf { it.isNotEmpty() }?.let {
                PrefetchPolicy.selectCandidates(
                    it,
                    meteredNetwork = meteredNetwork,
                    dataSaverEnabled = featureOptions.dataSaverEnabled,
                )
            }?.takeIf { it.isNotEmpty() } ?: return
            val now = SystemClock.elapsedRealtime()
            val keys = selected.map { keyOf(it) }
            keys.takeUnless {
                (it == lastCandidateKeys &&
                    now - lastCandidatePrefetchMs < ExoMusicPlayer.CANDIDATE_REPEAT_MS) ||
                    now - lastCandidatePrefetchMs < ExoMusicPlayer.CANDIDATE_MIN_INTERVAL_MS
            } ?: return
            lastCandidateKeys = keys
            lastCandidatePrefetchMs = now
            selected.forEach { song ->
                songRegistry[keyOf(song)] = song
                urlResolver.peek(
                    UrlResolver.keyOf(keyOf(song), qualityFor(song)),
                ) ?: urlResolver.prefetch(scope, listOf(song), qualityFor(song))
            }
    }

    /** 重试解析落地：代次/当前曲/队列下标逐道守卫，过期结果绝不重建 */
    internal suspend fun retryResolve(song: Song, songKey: String, gen: Long) : Unit = with(host) {
            val outcome = resolveCatching(song, qualityFor(song), force = true)
            alive(gen, queuePending) ?: return
            _state.value.currentSong?.takeIf { keyOf(it) == songKey }
                ?: return
            outcome.cached ?: run {
                // 候选序列全失败：停下，报错只进内部日志不弹用户，不假装播放中
                logPlaybackWarn("retry exhausted song=${song.id} error=${outcome.error}")
                desiredPlayWhenReady = false
                exoPlayer.pause()
                updateState {
                    it.copy(
                        isBuffering = false,
                        isPlaying = false,
                        playWhenReady = false,
                        error = "「${song.title}」${outcome.error ?: "重试失败"}",
                    )
                }
                return
            }
            val snapshot = _state.value
            val index = listOf(
                exoPlayer.currentMediaItemIndex, snapshot.index,
            ).firstOrNull { it in snapshot.queue.indices } ?: return
            rebuild(
                snapshot.queue,
                index,
                exoPlayer.currentPosition.coerceAtLeast(0L),
                playWhenReady = true,
                // 离线兜底 file: 不进直链缓存，必须把地址直接带进重建，
                // 否则懒解析 peek 未命中又打转回解析
                currentResolvedUrl = outcome.cached.url,
            )
    }

    fun replaceCurrent(song: Song) : Unit = with(host) {
            alive() ?: return
            val snapshot = _state.value
            val index = snapshot.index
            val current = snapshot.currentSong
                ?.takeIf { index in snapshot.queue.indices }
                ?: run {
                    play(song)
                    return
                }
            current.takeUnless { keyOf(it) == keyOf(song) } ?: return
            val position = exoPlayer.currentPosition.coerceAtLeast(0L)
            val newQueue = snapshot.queue.toMutableList().apply { this[index] = song }
            // 原进度寄存给 setQueue 消费，首曲落地时带上（时长对不齐时 Exo 钳制）
            nextQueueSeekMs = position
            setQueue(newQueue, index)
    }

    fun setQuality(quality: AudioQuality) : Unit = with(host) {
            alive() ?: return
            quality.takeUnless { it == this.quality } ?: return
            this.quality = quality
            val gen = queueGen
            val qGen = ++qualityGen
            val switching = _state.value.queue.isNotEmpty()
            updateState {
                it.copy(
                    quality = quality,
                    // 旧档位的实际音质在新档位落地前不能继续冒充
                    actualQuality = it.actualQuality.takeUnless { switching },
                    isQualitySwitching = switching,
                )
            }
            _state.value.queue.takeIf { !queuePending && it.isNotEmpty() }
                ?.let { scope.launch { applyQualityChange(gen, qGen) } }
            // queuePending 时 setQueue 的解析循环会按新音质重解析首曲，这里不用重建
            persist()
    }

    /** 新音质解析落地：失败保留旧流，过期（切歌/换队列/又切音质）直接作废 */
    internal suspend fun applyQualityChange(gen: Long, qGen: Long) : Unit = with(host) {
            val song = _state.value.currentSong ?: run {
                qGen.takeIf { it == qualityGen }?.let {
                    updateState { it.copy(isQualitySwitching = false) }
                }
                return
            }
            // 省流量封顶时按封顶档解析：用户档位只记意图，不绕过封顶费流量
            val outcome = resolveCatching(song, qualityFor(song), force = true)
            outcome.cached ?: run {
                listOf(gen == queueGen, qGen == qualityGen, !isReleased)
                    .takeIf { checks -> checks.all { it } } ?: return
                // 新档解析失败保留旧流（下行 updateState）
                // 新档解析失败：保留旧流继续播，报错只进内部日志，不 rebuild
                logPlaybackWarn("quality switch failed error=${outcome.error}")
                // 进懒解析再把整链重跑一遍
                updateState {
                    it.copy(
                        isQualitySwitching = false,
                        error = "音质切换失败：${outcome.error ?: "解析失败"}",
                    )
                }
                return
            }
            // 等待期间切歌/暂停/seek/换队列/又切音质：完成时重读现状，绝不拿过期快照把用户拽回旧歌旧进度、
            // 或把暂停复活。被更新的切音质取代时不关指示——新那次落地时会关。
            alive(gen) ?: return
            qGen.takeIf { it == qualityGen } ?: return
            queuePending.takeUnless { it } ?: return
            val snapshot = _state.value
            // 队列内切歌不换代次：解析的是旧曲、当前已是新曲时绝不能把旧曲直链塞进新曲的 MediaItem（播 A 的音
            // 频挂 B 的标题）。新曲起播时已按新音质解析，这里只关切换指示。
            snapshot.currentSong?.takeIf { keyOf(it) == keyOf(song) }
                ?: run {
                    updateState { it.copy(isQualitySwitching = false) }
                    return
                }
            val index = exoPlayer.currentMediaItemIndex
                .takeIf { it in snapshot.queue.indices }
                ?: run {
                    updateState { it.copy(isQualitySwitching = false) }
                    return
                }
            rebuild(
                snapshot.queue,
                index,
                exoPlayer.currentPosition.coerceAtLeast(0L),
                exoPlayer.playWhenReady,
                currentResolvedUrl = outcome.cached?.url,
            )
            updateState { it.copy(isQualitySwitching = false) }
    }

    internal fun resolveFromCache(dataSpec: DataSpec): DataSpec = with(host) {
            // 已经是真实直链 → 原样放行。少了这一句，会把 https 链接的 lastPathSegment 当歌曲 id 去查缓存，
            // 永远查不到。
            dataSpec.takeIf { it.uri.scheme in ExoMusicPlayer.PASSTHROUGH_SCHEMES }
                ?.let { return it }

            // yieyu://song/{source}/{id}：键带平台，跨平台同 id 不串链
            val segments = dataSpec.uri.pathSegments
                .takeIf { it.size >= 2 }
                ?: throw IOException("非法的媒体地址：${dataSpec.uri}")
            val source = segments[0]
            val songId = segments[1]
            val songKey = "$source|$songId"
            val entry = urlResolver.peek(UrlResolver.keyOf(songKey, requestedQuality()))
                ?: throw UrlNotReadyException(songKey)
            // 请求头仍然按解析后的 URL 注入（HeaderAwareDataSources 会查 UrlResolver.headersFor）
            return dataSpec.buildUpon().setUri(Uri.parse(entry.url)).build()
    }

    internal fun keyOf(song: Song): String = with(host) {
        "${song.source.name}|${song.id}"
    }

    /** 本曲解析请求档：降档梯子写过的用降档档，否则用户档位经省流量封顶。 */
    internal fun qualityFor(song: Song): AudioQuality = with(host) {
            effectiveQuality[keyOf(song)] ?: requestedQuality()
    }

    internal fun degradeQuality(song: Song): AudioQuality? = with(host) {
            val next = AudioQuality.entries
                .getOrNull(qualityFor(song).ordinal - 1) ?: return null
            effectiveQuality.takeIf { it.size >= ExoMusicPlayer.REGISTRY_CAPACITY }?.clear()
            effectiveQuality[keyOf(song)] = next
            return next
    }

    internal fun requestedQuality(): AudioQuality = with(host) {
            featureOptions.effectiveQuality(quality, meteredNetwork)
    }

    internal fun prefetchAhead() : Unit = with(host) {
            val snapshot = _state.value
            snapshot.queue.takeIf { it.isNotEmpty() } ?: return
            // 拿到链立刻播不再请求：落地/切歌不预解析下一首打别的平台，
            // 无缝确保只在曲尾 45s 窗口（ticker）触发，息屏推进仍有直链。
            refreshPodcastStateForCurrent()
            resumePodcastIfNeeded(snapshot)
    }

    /** 播客续播：单曲循环重播不续——那是明确要从头再听一遍 */
    internal fun resumePodcastIfNeeded(snapshot: PlaybackState) : Unit = with(host) {
            val currentSong = podcastLocalSong(snapshot.currentSong)
                ?.takeIf { snapshot.playMode != PlayMode.SINGLE_LOOP }
                ?: return
            val resumeMs = PodcastLogic.resumePositionMs(podcastStore.entry(currentSong.id))
                ?.takeIf { exoPlayer.currentPosition < it - 1_000L }
                ?: return
            seekInternal(resumeMs, resetAnalysis = false)
            _positionMs.value = resumeMs
    }
}
