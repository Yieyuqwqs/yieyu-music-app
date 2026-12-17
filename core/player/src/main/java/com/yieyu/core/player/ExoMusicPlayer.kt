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

/** warmUp 解析成功后是否要 (重新) prepare（纯逻辑，单测守）。 */
internal object WarmUpPreparePolicy {
    fun shouldPrepare(playbackState: Int): Boolean =
        playbackState != Player.STATE_ENDED
}

/** 自动推进的纯逻辑（单测守）：歌播完必须自己往下走，不等用户手点。根因（2026-12-12 真机「听完不自动下一首、
 * 手动点才行」）：推进此前全靠 Exo playlist 内部 advance + 下一首预先可播。 */
internal object AutoAdvancePolicy {

    /** ENDED 时的去向：停下标记完成 / 重播当前首 / 推进到某下标 */
    sealed interface EndedAction {
        data object Stop : EndedAction
        data object ReplayCurrent : EndedAction
        data class AdvanceTo(val index: Int) : EndedAction
    }

    /** Exo 的 repeat/shuffle → 界面播放模式。 */
    fun playModeOf(repeatMode: Int, shuffleEnabled: Boolean, current: PlayMode): PlayMode =
        when {
            shuffleEnabled -> PlayMode.SHUFFLE
            repeatMode == Player.REPEAT_MODE_ONE -> PlayMode.SINGLE_LOOP
            repeatMode == Player.REPEAT_MODE_ALL -> PlayMode.LIST_LOOP
            else -> current
        }

    /** warmUp 的目标下标：在候选下标（Exo 当前、Exo 下一首、
     * state 当前）里找歌曲键对上的那一份。同一首歌在队列出现两次时靠下标区分，候选之外的一律不认——用户已切走的旧解析不能回魂。 */
    fun warmUpTargetIndex(
        songKey: String,
        candidateIndices: List<Int>,
        keyAt: (Int) -> String?,
    ): Int? = candidateIndices.distinct().firstOrNull { keyAt(it) == songKey }

    /** STATE_ENDED 的去向。 */
    fun endedAction(
        playMode: PlayMode,
        queueSize: Int,
        currentIndex: Int,
        exoNextIndex: Int,
        wantPlay: Boolean,
        sleepStopDue: Boolean,
    ): EndedAction {
        Unit.takeIf { !wantPlay || sleepStopDue || queueSize <= 0 }
            ?.let { return EndedAction.Stop }
        Unit.takeIf { playMode == PlayMode.SINGLE_LOOP || queueSize == 1 }
            ?.let { return EndedAction.ReplayCurrent }
        val current = currentIndex.coerceIn(0, queueSize - 1)
        // 随机模式认 Exo 算好的下一首；拿不到（repeat 被改关时为
        // INDEX_UNSET）就顺序绕回，宁可顺序也别停在曲尾
        val target = exoNextIndex.takeIf { it in 0 until queueSize && it != current }
            ?: (current + 1) % queueSize
        return EndedAction.AdvanceTo(target)
    }

    /** 曲尾卡死的去向（ticker 每 250ms 问一次，[stuckForMs] 是「想播却没在播、
     * 位置贴在曲尾」已持续的时长）。 */
    fun stuckAtEndAction(
        playMode: PlayMode,
        queueSize: Int,
        currentIndex: Int,
        exoNextIndex: Int,
        wantPlay: Boolean,
        sleepStopDue: Boolean,
        positionMs: Long,
        durationMs: Long,
        playbackState: Int,
        isPlaying: Boolean,
        suppressed: Boolean,
        stuckForMs: Long,
    ): EndedAction? {
        val candidate = isStuckCandidate(
            wantPlay, isPlaying, suppressed, positionMs, durationMs, playbackState,
        )
        val graceMs = STUCK_GRACE_MS_BY_STATE[playbackState] ?: STUCK_GRACE_MS
        return when {
            !candidate || stuckForMs < graceMs -> null
            else -> endedAction(
                playMode, queueSize, currentIndex, exoNextIndex,
                wantPlay = true, sleepStopDue = sleepStopDue,
            )
        }
    }

    /** 曲尾卡死候选（宽限未计）：ticker 靠它决定计时保留还是清零，与判定共用一份 */
    fun isStuckCandidate(
        wantPlay: Boolean,
        isPlaying: Boolean,
        suppressed: Boolean,
        positionMs: Long,
        durationMs: Long,
        playbackState: Int,
    ): Boolean {
        val atEnd = durationMs > 0L && positionMs >= durationMs - STUCK_AT_END_WINDOW_MS
        return wantPlay && !isPlaying && !suppressed && atEnd &&
            playbackState in STUCK_AT_END_STATES
    }

    /** 贴尾窗口：位置进最后 300ms 还没推进才算贴尾（ticker 250ms 一跳，不漏检） */
    private const val STUCK_AT_END_WINDOW_MS = 300L
    private const val STUCK_GRACE_MS = 500L

    /** 会贴尾卡死的状态；BUFFERING 宽限更长（可能真在加载） */
    private val STUCK_GRACE_MS_BY_STATE = mapOf(
        Player.STATE_BUFFERING to 2_000L,
    )
    private val STUCK_AT_END_STATES = setOf(
        Player.STATE_READY,
        Player.STATE_BUFFERING,
        Player.STATE_ENDED,
        Player.STATE_IDLE,
    )
}

/** 唯一播放器实现：只播网络 URL 流，不扫描本地文件、不做任何脚本解析。 */
@Singleton
class ExoMusicPlayer @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val urlResolver: UrlResolver,
    private val store: PlaybackStore,
    private val playbackSettings: PlaybackSettings,
    private val audioEffectSettings: AudioEffectSettings,
    private val artworkCache: ArtworkCache,
    private val artworkSource: ArtworkSource,
    private val serviceStarter: PlaybackServiceStarter,
    private val dataUsage: DataUsageRepository,
    private val spatialPlacementStore: SpatialPlacementStore,
    private val podcastStore: PodcastStore,
) : MusicPlayer {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 播放类功能设置（倍速/变调/淡化/无缝/响度）：统一偏好，重启恢复 */
    @Volatile
    private var featureOptions: PlaybackOptions = playbackSettings.options()

    /** 默认网络计费监听（省流量数据源）；初值同步可读，变化走 init 里的收集 */
    private val meteredNetworkMonitor = MeteredNetworkMonitor(appContext)

    /** 音效调音参数（EQ/混响/环绕/Vinyl/Hi-Res/主增益/HRTF 意图）：setter 写、init 恢复 */
    @Volatile
    private var effectOptions: AudioEffectOptions = audioEffectSettings.options()

    /** 空间声场定位（独立偏好）：字段初始化即读，第一次 prepare 前就位 */
    @Volatile
    private var spatialState: SpatialPlacementState = spatialPlacementStore.load()

    /** 头部追踪运行时状态：默认关（传感器不注册、零耗电），重启不自动恢复（同 HRTF 取舍，
     * 只留 pendingRestore 提示）。 */
    @Volatile
    private var headTrackingOn: Boolean = false

    @Volatile
    private var headTrackingSensitivity: Float = effectOptions.headTrackingSensitivity

    private val headYawSmoother = YawSmoother()

    @Volatile
    private var smoothedHeadYawRad: Float = 0f
    private var lastHeadPoseNanos: Long = 0L
    private var lastSpatialApplyNanos: Long = 0L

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

    private val resolver = ResolvingDataSource.Resolver { dataSpec -> resolveFromCache(dataSpec) }

    // 拉流恢复旧版口径：DefaultHttpDataSource（不传 OkHttp client），跨协议重定向跟随、
    // 20/25 秒超时，见 LegacyStreamingPolicy。
    private val httpFactory = HeaderAwareDataSources.create(
        context = appContext,
        headersFor = { uri -> urlResolver.headersFor(uri.toString()) },
        ekeyFor = { uri -> urlResolver.ekeyFor(uri.toString()) },
        // 主链 403/断流时 DataSource 层直接切同流备用 CDN，不整首重解析
        backupUrlFor = { uri -> urlResolver.backupUrlFor(uri.toString()) },
        // 流量计量：播放流真实字节，按实际播的平台归因（换源后算实际平台）；
        // 省流量封顶中顺带算节省估算。回调在 Loader 线程，计量层内存聚合不阻塞。
        onNetworkBytes = { bytes -> recordPlaybackBytes(bytes) },
    )

    private val dataSourceFactory = ResolvingDataSource.Factory(httpFactory, resolver)

    private val _spectrum = MutableStateFlow(FloatArray(NativeAudioBridge.BIN_COUNT))
    override val spectrum: StateFlow<FloatArray> = _spectrum.asStateFlow()

    /** 节拍脉冲 0..1：与频谱同一 20fps 拉取循环更新，不另起时钟 */
    private val _beatPulse = MutableStateFlow(0f)
    override val beatPulse: StateFlow<Float> = _beatPulse.asStateFlow()

    /** 头部追踪实时偏航（度，向右为正）：独立流，只有读数叶子收集 */
    private val _headYawDegrees = MutableStateFlow(0f)
    override val headYawDegrees: StateFlow<Float> = _headYawDegrees.asStateFlow()

    override suspend fun audioFeaturesSnapshot(): Map<String, SongAudioFeatures> {
        // 冷启动后用户直接进情绪电台时缓存可能还没 load 完：先确保读盘，
        // 免得把「还没读完」误报成「没有分析数据」
        tempoKeyCache.takeUnless { it.loaded }?.load()
        return tempoKeyCache.snapshot()
    }

    /** BPM/调性结果缓存（命中不重复分析，只留节拍脉冲） */
    private val tempoKeyCache = TempoKeyCache(appContext)

    /** 当前曲特征是否由缓存供数（是则不轮询内核、不覆盖显示） */
    @Volatile
    private var tempoKeyFromCacheKey: String? = null

    /** 和弦显示平滑（2Hz 喂短时色度估计；切歌 reset，不串上一首和弦） */
    private val chordTracker = com.yieyu.core.domain.util.ChordTracker()

    /** 升频（Hi-Res）：默认关。开了之后下一次管道重建（换歌/seek）才生效 */
    private val hiresProcessor = HiresAudioProcessor()

    /** 头追：传感器线程算姿态 → 处理器 → C 侧。没耳机也能用，只是听不出方向 */

    private val headTracker = HeadTracker(appContext) { pose, sensorYawDegrees ->
        // Steam Audio 真 HRTF 链（SDK 未链入时 setHrtfListener 内部如实旁路）
        spectrumProcessor.setHrtfListener(pose)
        headTrackingOn.takeIf { it }?.let { onHeadYaw(sensorYawDegrees) }
    }

    /** 传感器偏航（传感器线程）：平滑防抖 + 节流下发声场链 */
    private fun onHeadYaw(sensorYawDegrees: Float) {
        val now = SystemClock.elapsedRealtimeNanos()
        val dtMs = lastHeadPoseNanos.takeIf { it != 0L }
            ?.let { (now - it) / 1_000_000f } ?: 20f
        lastHeadPoseNanos = now
        // 低通平滑防抖；传感器采样已节流 50Hz，这里再节流声场下发到 50Hz 上限
        smoothedHeadYawRad = headYawSmoother.update(
            HeadTrackingLogic.headYawRadFromSensorYawDegrees(sensorYawDegrees),
            dtMs,
        )
        val degrees = Math.toDegrees(smoothedHeadYawRad.toDouble()).toFloat()
        degrees.takeIf {
            kotlin.math.abs(it - _headYawDegrees.value) >= 0.5f
        }?.let { _headYawDegrees.value = it }
        now.takeIf { it - lastSpatialApplyNanos >= 20_000_000L }
            ?.let {
                lastSpatialApplyNanos = it
                applySpatialChain()
            }
    }

    /** 最近一次换房间到底有没有装到 IR（界面显示"真实 IR / 算法内核"用） */
    @Volatile
    private var irLoaded = false

    /** 上一次真正装载过 IR 的房间号：用来避免每次拖推子都重装；当前装载的 IR 身份键：
     * "builtin:<preset>" / "synth:<id>" /"imported:<id>" / "off"。 */
    private var lastIrKey: String = "none"


    /** 音频抽头（第三版）：音频线程只把 PCM 交给 C 侧环形缓冲，
     * FFT 由下面的频谱拉取循环在 UI 线程做 —— 音频回调里没有 JNI 重活。 */
    private val spectrumProcessor = SpectrumAudioProcessor()

    /** 高质量变速/变调（相位声码器）：与 Sonic 在链内二选一，入口仍是倍速/变调 */
    private val vocoderProcessor = VocoderAudioProcessor()

    /** 左右平衡/单耳混音：常驻链内，拖滑杆下一块缓冲生效；中性时逐字节直通 */
    private val balanceProcessor = ChannelBalanceProcessor().apply {
        set(
            effectOptions.channelBalance,
            MonoMode.fromOrdinal(effectOptions.monoMode),
        )
    }

    /** 空间声场手动定位（声像+ITD+头影+早期反射近似）：初始位置按持久化就位 */
    private val spatialProcessor = SpatialPlacementProcessor().apply {
        setPlacement(spatialState.enabled, spatialState.x, spatialState.y)
    }

    /** 个人 HRTF（参数化近似）：空间定位之后，ITD/头影/耳廓凹陷归它 */
    private val personalHrtfProcessor = PersonalHrtfProcessor()

    /** 输出格式探针：链尾实测送往 sink 的采样率/位深/声道（直通状态显示用） */
    private val outputProbe = OutputFormatProbe { format ->
        probeFormat = format
        refreshBitPerfectState()
    }

    @Volatile
    private var probeFormat: OutputFormat? = null

    /** USB DAC 枚举/热插拔监听；回调在主线程，变化才触发 */
    private val usbDacMonitor = UsbDacMonitor(appContext) { capability, info ->
        onUsbDacChanged(capability, info)
    }

    @Volatile
    private var usbDac: UsbDacCapability? = null

    @Volatile
    private var usbDacInfo: AudioDeviceInfo? = null

    /** 直通是否真生效（开关开 + DAC 在场）的缓存：音量/增益/静音裁剪热路径读它 */
    @Volatile
    private var bitPerfectActive = false

    /** 最近一次 Extractor 解析到的 DSD 流（DoP 载波判定/切歌识别用） */
    @Volatile
    private var lastDsdInfo: DsdStreamInfo? = null

    @Volatile
    private var lastDsdSongKey: String? = null

    /** 处理器链：抽头效果链 → 升频 → 静音跳过 → Sonic → 声码器。倍速/变调路由与进度换算都归链管（
     * 见 YieyuAudioProcessorChain），高质量关时与 Media3 默认链逐项一致。 */
    private val processorChain = YieyuAudioProcessorChain(
        customProcessors = buildList<AudioProcessor> {
            listOf(spectrumProcessor).takeIf { AUDIO_TAP_ENABLED }
                ?.forEach { add(it) }
            // 空间定位在升频之前：它只收 PCM16，升频后的高采样率不该让它旁路
            add(spatialProcessor)
            add(personalHrtfProcessor)
            // 平衡/单耳在效果之后、升频之前：声像调整作用于最终听到的信号
            add(balanceProcessor)
            add(hiresProcessor)
            // 探针在链尾：测的是升频后真正送往 sink 的格式
            add(outputProbe)
        }.toTypedArray(),
        vocoder = vocoderProcessor,
    ).apply { setHqEnabled(featureOptions.hqStretch) }

    private val exoPlayer: ExoPlayer = ExoPlayer.Builder(appContext)
        .setRenderersFactory(
            SpectrumRenderersFactory(
                appContext,
                spectrumProcessor,
                enableAudioTap = AUDIO_TAP_ENABLED,
                hires = hiresProcessor,
                chain = processorChain,
            ),
        )

        .setMediaSourceFactory(
            DefaultMediaSourceFactory(
                dataSourceFactory,
                // DSD Extractor 排在默认链前（sniff 只认 DSF/DFF 魔数）；
                // DoP 与否在解析到流信息时按直通+DAC 能力判定
                DsdExtractorsFactory { info -> decideDop(info) },
            ),
        )
        // 焦点与耳机拔出都由 AudioInterruptionController 自管：Exo 自带处理只有「抢/不抢」两档，
        // 做不了导航压低音量，耳机拔出也没有独立开关。两处都关掉，避免双重处理打架。
        .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ false)
        .setHandleAudioBecomingNoisy(false)
        // 息屏保 CPU+WiFi：下一首解析/拉流不被 Doze 冻住（WAKE_LOCK 权限已声明）
        .setWakeMode(C.WAKE_MODE_NETWORK)
        // 缓冲恢复旧版：不设 LoadControl，吃 Media3 默认值（min/max 50s、
        // 首播 2.5s）。
        .build()

    /** 给 MediaSession 的播放器：包了一层车载歌词 metadata 写入（[
     * CarLyricMetadataPlayer]），其余行为与 ExoPlayer 完全一致。 */
    private val sessionPlayer = CarLyricMetadataPlayer(exoPlayer)

    /** 只给 MediaSessionService 用，UI 层永远拿不到 ExoPlayer */
    internal val player: Player get() = sessionPlayer

    /** 三条独立增益线相乘下发 exoPlayer.volume：淡入淡出包络 [envelopeVolume]、
     * 焦点压低 [duckFactor] 与音乐闹钟渐强 [alarmFadeFactor]。 */
    private var envelopeVolume = 1f
    private var duckFactor = 1f
    private var alarmFadeFactor = 1f

    private fun applyVolume() {
        // 直通时软件音量必须钉在 1.0：淡化/压低/闹钟渐强都是样本缩放，
        // 会毁 bit-perfect 与 DoP 标记。音量交给系统媒体音量/DAC 硬件音量。
        exoPlayer.volume = bitPerfectActive.takeIf { it }?.let { 1f }
            ?: (envelopeVolume * duckFactor * alarmFadeFactor)
                .coerceIn(0f, 1f)
    }

    override fun setAlarmFadeFactor(factor: Float) {
        alive() ?: return
        alarmFadeFactor = factor.finiteCoerceIn(0f, 1f, 1f)
        applyVolume()
    }

    private fun setEnvelopeVolume(value: Float) {
        envelopeVolume = value.coerceIn(0f, 1f)
        applyVolume()
    }

    /** 临时打断暂停中但保留播放意图（界面显示播放中，点暂停可取消自动续播） */
    private var interruptionPausedWithIntent = false

    /** 声音打断控制器：来电暂停+自动续播、导航压低（DUCK 档）、别的播放器抢走暂停不续播、
     * 耳机拔出暂停。策略纯逻辑见 AudioInterruptionPolicy，这里只把 Decision 落到播放器上。 */
    private val interruptionController = AudioInterruptionController(
        context = appContext,
        initialBehavior = featureOptions.audioFocus,
        initialPauseOnNoisy = featureOptions.pauseOnNoisy,
        initialDuckVolumePercent = featureOptions.duckVolumePercent,
        callbacks = object : AudioInterruptionController.Callbacks {
            override fun intendsPlay(): Boolean =
                _state.value.playWhenReady || desiredPlayWhenReady

            override fun pauseForInterruption(clearPlayIntent: Boolean) {
                fadeInJob?.cancel()
                setEnvelopeVolume(1f)
                interruptionPausedWithIntent = !clearPlayIntent
                clearPlayIntent.takeIf { it }
                    ?.let { desiredPlayWhenReady = false }
                exoPlayer.pause()
                updateState {
                    // 清意图连 playWhenReady/缓冲一起落；保留意图只落 isPlaying，
                    // 界面仍显示播放中，用户点暂停可取消自动续播
                    listOf(
                        it.copy(isPlaying = false),
                        it.copy(
                            playWhenReady = false,
                            isPlaying = false,
                            isBuffering = false,
                        ),
                    )[clearPlayIntent.asBit()]
                }
                persist()
                resetSpectrum()
            }

            override fun resumeAfterInterruption() {
                interruptionPausedWithIntent = false
                alive() ?: return
                exoPlayer.mediaItemCount.takeIf { it > 0 } ?: return
                desiredPlayWhenReady = true
                exoPlayer.takeIf { it.playbackState == Player.STATE_IDLE }
                    ?.prepare()
                exoPlayer.play()
                serviceStarter.ensureStarted(foreground = true)
                updateState { it.copy(playWhenReady = true, error = null, isCompleted = false) }
            }

            override fun setDuckFactor(factor: Float) {
                duckFactor = factor
                applyVolume()
            }
        },
    )

    private val _state = MutableStateFlow(
        PlaybackState(
            gain = effectOptions.masterGain ?: 1f,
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
            headTrackingAvailable = headTracker.available,
            headTrackingPendingRestore = effectOptions.headTrackingWanted,
            headTrackingSensitivity = effectOptions.headTrackingSensitivity,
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
            hearingCapEnabled = featureOptions.hearingCapEnabled,
            hearingCapDb = featureOptions.hearingCapDb,
            // HRTF 不自动恢复：只标记「上次开着」，界面提示手动打开
            hrtfPendingRestore = effectOptions.hrtfWanted,
            carLyricMode = featureOptions.carLyricMode,
            dataSaverEnabled = featureOptions.dataSaverEnabled,
            dataSaverQuality = featureOptions.dataSaverQuality,
            meteredNetwork = meteredNetworkMonitor.metered.value,
            channelBalance = effectOptions.channelBalance,
            monoMode = MonoMode.fromOrdinal(effectOptions.monoMode),
            podcastMode = featureOptions.podcastMode,
            podcastSkipSilence = featureOptions.podcastSkipSilence,
        ),
    )
    override val state: StateFlow<PlaybackState> = _state.asStateFlow()

    /** 逐 tick 进度独立流：只有进度叶子节点收集，不驱动整页重组 */
    private val _positionMs = MutableStateFlow(0L)
    override val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    /** 波形独立流：1Hz 且覆盖变化才更新，只有进度条叶子收集 */
    private val _waveform = MutableStateFlow(WaveformState.EMPTY)
    override val waveform: StateFlow<WaveformState> = _waveform.asStateFlow()

    @Volatile
    private var isReleased = false
    private var lastPersistMs = 0L

    /** 队列代次：setQueue/stop/release/用户先行操作时递增。 */
    @Volatile
    private var queueGen = 0L

    /** 切音质代次：连切两次时只有最后一次能重建 */
    @Volatile
    private var qualityGen = 0L

    /** setQueue 解析窗口内用户想要的播放意图（窗口内 pause/resume 只改这里） */
    @Volatile
    private var desiredPlayWhenReady = false

    /** setQueue 解析窗口内 Exo 队列还是旧的，此时传输动作要走 state 队列 */
    @Volatile
    private var queuePending = false

    // 释放门：未释放给 Unit、已释放/代次过期给 null，调用点 ?: return 收口
    private fun alive(): Unit? = Unit.takeUnless { isReleased }

    private fun alive(gen: Long): Unit? =
        Unit.takeUnless { isReleased || gen != queueGen }

    private fun alive(gen: Long, pending: Boolean): Unit? =
        Unit.takeUnless { isReleased || gen != queueGen || pending }

    private fun alivePending(): Unit? =
        Unit.takeUnless { isReleased || queuePending }

    /** 自己下发 repeat/shuffle 中：回调不是外部改动，别同步回 state 打架 */
    private var applyingPlayMode = false

    /** 解析窗口内的 seek 目标，落队列时一并应用 */
    private var pendingSeekMs: Long? = null

    /** 下一次 setQueue 的起始进度（手动换源保进度用）：setQueue 会清 pendingSeekMs，
     * 且首曲缓存命中时解析可能同步落地，事后补写来不及，所以先寄存、setQueue 消费。 */
    private var nextQueueSeekMs: Long? = null

    private var recoveryJob: Job? = null
    private var warmUpJob: Job? = null

    /** 在飞 warmUp 解析的是哪首：transition 补叫时同歌不重复起、异歌要换人 */
    private var warmUpKey: String? = null

    /** 曲尾卡死计时：贴尾的是哪首（下标+键）、从何时起（见 AutoAdvancePolicy.stuckAtEndAction） */
    private var stuckAtEndIdentity: String? = null
    private var stuckAtEndSinceMs = 0L

    /** setQueue 首曲解析任务：快速连点不同歌时直接取消旧解析，不只是代次作废 */
    private var setQueueJob: Job? = null

    /** 投机预解析节流：上一批候选 key 与时刻（见 prefetchCandidates） */
    private var lastCandidateKeys: List<String> = emptyList()
    private var lastCandidatePrefetchMs = 0L

    /** 连续失败计数：全队列都播不了时停下报错，不能 wrap 着无限跳歌打网络 */
    private var consecutiveFailures = 0

    /** 用户在冷启动恢复完成前先行操作过：restore 必须让路，不能劫持 */
    @Volatile
    private var userTouched = false

    /** 落盘操作合并：高频调用只保留最新一份，串行执行不乱序。清盘（stop）也走同一条队列——以前清盘是独立协程，
     * 与在飞的保存竞态时旧快照可能后落盘，把已停掉的队列在冷启动复活。 */
    private sealed interface PersistOp {
        data class Save(val snapshot: PlaybackSnapshot, val progressOnly: Boolean) : PersistOp
        data object Clear : PersistOp
    }

    private var pendingPersist: PersistOp? = null
    private var persistRunning = false

    /** 最近一次完整落盘成功的队列（引用相等才走进度-only 快写） */
    private var lastSavedQueue: List<Song>? = null

    /** 封面预取在飞集合：同 URL 不重复起协程 */
    private val artworkInFlight = mutableSetOf<String>()

    /** 已试过 http 回退的歌（key 带代次语义：换队列时清空），防止失败后无限回退 */
    private val fallbackTried = mutableSetOf<String>()

    /** 用户选的音质档位；省流量封顶只影响解析时用的档位，不改这个值 */
    @Volatile
    private var quality: AudioQuality = AudioQuality.HIGH

    @Volatile
    private var meteredNetwork: Boolean = meteredNetworkMonitor.metered.value

    // ---- 播放类功能运行时状态 ----；用户主增益（state.gain）；
    // 响度增益叠在它上面一起下发 C 层。
    @Volatile
    private var masterGain: Float = effectOptions.masterGain ?: 1f

    /** 响度均衡当前施加的增益 dB（慢速逼近目标，不是压缩器） */
    @Volatile
    private var loudnessGainDbCurrent: Float = 0f

    /** 分析 tick 计数（250ms/tick，波形 1Hz 更新用） */
    private var analysisTick = 0L

    /** 已下发给处理器的波形目标时长；0 = 未知，等真实时长再设 */
    private var waveformTargetDurationMs = 0L

    /** 本曲已跳过首部静音的歌曲键（每曲只跳一次，防与用户 seek 打架） */
    private var headTrimmedKey: String? = null

    /** 本曲已触发尾部裁剪的歌曲键（防 tick 重复切歌） */
    private var tailTrimmedKey: String? = null

    private var sleepJob: Job? = null

    /** 「播完本曲停」绑定的歌曲键：手动切走 = 用户改主意，定时作废 */
    private var sleepTargetKey: String? = null

    /** A-B 循环绑定的歌曲键 */
    private var abLoopKey: String? = null

    private var fadeInJob: Job? = null

    /** 无缝：上次为哪首下一曲做过直链确保（防 ticker 每 250ms 重复打解析） */
    private var gaplessEnsuredKey: String? = null
    private var gaplessEnsuredAtMs: Long = 0L

    private val listener = object : Player.Listener {

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            mediaItem ?: return
            // 换了歌：假无损的统计必须清零，否则会把上一首的频谱算到这一首头上
            val songs = _state.value.queue
            // 按 Exo 的当前下标定位，不按 song id 反查：队列里同一首歌出现两次时
            // indexOfFirst 永远拉回第一份，hasNext/预取/持久化全错位。
            val index = exoPlayer.currentMediaItemIndex
                .takeIf { it in songs.indices } ?: return
            // 切歌前把上一首播客进度落盘（自然播完时位置在曲尾，记为已听完）
            _state.value.currentSong
                ?.takeIf { keyOf(it) != keyOf(songs[index]) }
                ?.let {
                    recordPodcastProgress(
                        it, _positionMs.value, _state.value.durationMs,
                    )
                }
            // 实际音质/来源/换源标注同属一条缓存条目，一次 peek 取齐：
            // 手动换源过的歌切到它时标注不能丢（更不能冒充原平台）
            val cached = urlResolver.peek(
                UrlResolver.keyOf(keyOf(songs[index]), qualityFor(songs[index])),
            )
            updateState {
                it.copy(
                    index = index,
                    currentSong = songs[index],
                    positionMs = 0L,
                    durationMs = songs[index].durationMs,
                    isCompleted = false,
                    error = null,
                    playWhenReady = exoPlayer.playWhenReady,
                    actualQuality = cached?.actualQuality,
                    actualSource = cached?.actualSource,
                    sourceSwitchNote = cached?.sourceSwitchNote,
                    podcastBookmarks = emptyList(),
                    podcastChapters = emptyList(),
                )
            }
            onTrackTransition(songs[index], reason)
            prefetchAhead()
            warmArtwork()
            // 自动推进到一首懒解析还没就绪的歌：预加载期的 UrlNotReady 不报 onPlayerError、
            // 或错误先于 transition 送达时，warmUp 可能已被旧守卫挡掉/根本没被叫起。
            // 在飞 warmUp 解析的是别的歌（上一首的残留）时换人：它落地时目标已不在候选里会直接返回，
            // 不换人就没人给这首自愈。解析本身 single-flight，不重复打网关。
            notReadyKeyOf(exoPlayer.playerError)?.takeIf { key ->
                exoPlayer.playbackState != Player.STATE_READY &&
                    key == keyOf(songs[index]) &&
                    (warmUpJob?.isActive != true || warmUpKey != key)
            }?.let { key ->
                warmUpJob?.cancel()
                val gen = queueGen
                warmUpJob = scope.launch { warmUpThenPrepare(key, gen) }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // 控制器自己下发决策引发的回调不是用户意图，别再喂回焦点策略
            interruptionController.takeUnless { it.isApplyingDecision }
                ?.let { applyPlayIntent(playWhenReady) }
            // state.playWhenReady 是「意图」不是 exo 的瞬时值：
            // 临时打断暂停时 exo 已停但意图保留。取 exo 当前值而非回调参数——请求焦点被拒时控制器已在回调里同步暂停，参数还是旧的 true
            val intent = exoPlayer.playWhenReady || interruptionPausedWithIntent
            updateState {
                it.copy(
                    playWhenReady = intent,
                    // 暂停意图下不该常驻转圈；缓冲指示只在想播时有意义
                    isBuffering = it.isBuffering && intent,
                )
            }
            // 外部遥控（耳机键/车机）暂停也落盘，不只 UI 暂停
            playWhenReady.takeUnless { it }?.let { persist() }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    updateState { it.copy(isBuffering = true) }
                }
                Player.STATE_READY -> {
                    logPlayback(
                        "state READY durationMs=${exoPlayer.duration} " +
                            "playWhenReady=${exoPlayer.playWhenReady}",
                    )
                    consecutiveFailures = 0
                    updateState {
                        val duration = exoPlayer.duration.takeIf { d -> d > 0L } ?: it.durationMs
                        it.copy(isBuffering = false, durationMs = duration)
                    }
                }
                Player.STATE_ENDED -> {
                    // 淡出包络不能残留到下一轮播放
                    fadeInJob?.cancel()
                    setEnvelopeVolume(1f)
                    // 推进安全网：repeat 正常时 Exo 自己推进、不会进 ENDED；进了这里还想播就按界面模式补推进/重播，
                    // 不能只标记完成停在曲尾等用户手点（见 AutoAdvancePolicy）。真停下才标记完成。
                    handlePlaybackEnded().takeUnless { it }?.let {
                        updateState {
                            it.copy(
                                isBuffering = false,
                                isPlaying = false,
                                playWhenReady = false,
                                isCompleted = true,
                            )
                        }
                    }
                }
                Player.STATE_IDLE -> {
                    // IDLE = 没在播：状态只认播放器真实回调，
                    // 不许 playWhenReady 意图冒充播放中（没声假装播）
                    updateState { it.copy(isBuffering = false, isPlaying = false) }
                }
                else -> Unit
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updateState { it.copy(isPlaying = isPlaying) }
            isPlaying.takeUnless { it }?.let { resetSpectrum() }
        }

        // 外部控制器（车机/手表/系统面板）改 repeat/shuffle：
        // 同步回 state 并按界面模式归一 Exo（shuffle+repeat-one 这类界面表达不了的组合不能留着，否则 UI 显示随机、实际单曲循环）。
        override fun onRepeatModeChanged(repeatMode: Int) = syncPlayModeFromExo()

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) =
            syncPlayModeFromExo()

        private fun syncPlayModeFromExo() {
            applyingPlayMode.takeUnless { it } ?: return
            val current = _state.value.playMode
            val synced = AutoAdvancePolicy.playModeOf(
                exoPlayer.repeatMode,
                exoPlayer.shuffleModeEnabled,
                current,
            )
            // 模式没变也要归一：repeat OFF / shuffle+repeat-one
            // 这类组合映射回当前模式，但 Exo 内部仍是分叉状态
            applyPlayMode(synced)
            synced.takeUnless { it == current } ?: return
            updateState { it.copy(playMode = synced) }
            persist()
        }

        override fun onPlayerError(error: PlaybackException) {
            // 出错即没声：先落 isPlaying=false，自愈/收尾再决定去向，
            // 中间态不许状态栏假装播放中
            updateState { it.copy(isPlaying = false) }
            val notReadySongId = notReadyKeyOf(error)
            val gen = queueGen
            logPlaybackWarn(
                "playerError code=${error.errorCode} notReady=${notReadySongId != null} " +
                    "error=${error.javaClass.simpleName}: ${error.message}",
            )
            when {
                notReadySongId != null -> {
                    // 正常路径：缓存里还没有地址（首次播放 / 切到没预取的那首）
                    warmUpJob?.cancel()
                    warmUpJob = scope.launch { warmUpThenPrepare(notReadySongId, gen) }
                }
                // 单一 recovery：并发错误不能双重降档/双重跳歌
                recoveryJob?.isActive == true -> Unit
                else -> recoveryJob = scope.launch { recoverFromFailure(error, gen) }
            }
        }
    }

    /** 错误链里的懒解析未就绪歌曲键（cause 可能被 Media3 再包一层，整条链都查） */
    private fun notReadyKeyOf(error: PlaybackException?): String? =
        generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<UrlNotReadyException>()
            .firstOrNull()
            ?.songId

    /** STATE_ENDED 推进安全网（判定见 [AutoAdvancePolicy.endedAction]）
     * 。 */
    private fun handlePlaybackEnded(): Boolean {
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

    /** 任何入口（UI/通知/耳机键/车机）的播放意图都从这里进焦点策略：想播就请求焦点（被拒/延迟时控制器会同步暂停回来），
     * 想停就放弃焦点并取消自动续播约定。 */
    private fun applyPlayIntent(playWhenReady: Boolean) {
        desiredPlayWhenReady = playWhenReady
        playWhenReady.takeIf { it }
            ?.let { interruptionController.onUserPlay() }
            ?: run {
                interruptionPausedWithIntent = false
                interruptionController.onUserPause()
            }
    }

    init {
        exoPlayer.addListener(listener)
        // 车载歌词策略重启恢复（歌词行由 NowPlayingLyricStore 推送）
        sessionPlayer.setMode(featureOptions.carLyricMode)
        // 省流量：网络计费状态变化只影响之后解析的歌，不打断当前播放
        scope.launch { observeMeteredNetwork() }
        applyAudioFocusBehavior()
        // 播客跳过静音重启恢复（链内 SilenceSkipping，进度语义自动对齐）
        applySkipSilence()
        // 重启恢复倍速/变调/响度开关（增益链在 restore 拿到主增益后再叠一遍）
        applyPlaybackParameters()
        applyGainChain()
        // 重启恢复音效：必须在第一次 prepare 之前下发完，
        // 否则第一首歌会先以默认音效出声、再跳变成调好的样子
        restoreAudioEffects()
        // USB DAC 枚举 + 热插拔监听；直通意图在偏好里，设备在场才真生效
        usbDacMonitor.start()
        applyBitPerfect(rebuildPipeline = false)
        scope.launch { progressTicker() }
        // 频谱拉取：FFT 发生在 UI 线程，音频线程只往环形缓冲里拷样本
        scope.launch { spectrumTicker() }
        scope.launch { tempoKeyCache.load() }
        scope.launch { restore() }
    }

    /** 计费网络变化只影响之后解析的歌：封顶档位真变了才刷新下一首 */
    private suspend fun observeMeteredNetwork() {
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

    /** 频谱 + 节拍脉冲拉取（20fps）：暂停时不空转 FFT，脉冲归零画面静止 */
    private suspend fun spectrumTicker() {
        val bins = FloatArray(NativeAudioBridge.BIN_COUNT)
        while (true) {
            _state.value.isPlaying.takeIf { it }?.let {
                spectrumProcessor.analyze(bins).takeIf { count -> count > 0 }
                    ?.let { _spectrum.value = bins.copyOf() }
                // 节拍脉冲同节拍取（轻量通路，不跑自相关）；变化太小不发，
                // 免得叶子节点无谓重组
                spectrumProcessor.beatPulse().takeIf { pulse ->
                    kotlin.math.abs(pulse - _beatPulse.value) > 0.01f
                }?.let { pulse -> _beatPulse.value = pulse }
                delay(50)
            } ?: run {
                _beatPulse.takeIf { it.value != 0f }
                    ?.let { it.value = 0f }
                delay(500)
            }
        }
    }

    /** 把持久层的打断设置同步给控制器（init 与每次 setQueue 时调用：设置页/备份导入可能直写偏好，
     * 起播前对齐一次最稳）。正在播时切到共同播放会放弃焦点，切回抢焦点会立刻请求。 */
    private fun applyAudioFocusBehavior() {
        alive() ?: return
        val options = playbackSettings.options()
        interruptionController.onSettingsChanged(
            options.audioFocus, options.pauseOnNoisy, options.duckVolumePercent,
        )
    }

    /** 声音打断策略：持久化 + 立即生效，不用等下一次起播 */
    override fun setAudioFocusBehavior(
        behavior: AudioFocusBehavior,
        pauseOnNoisy: Boolean,
        duckVolumePercent: Int,
    ) {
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

    // ---------------------------------------------------------------- 队列

    /** 播放链路防御日志（tag yieyu-playback，与解析通道日志同 tag）：只记平台/音质/队列规模/状态码/耗时，
     * 不记歌名/id/直链/请求头，错误文案过 [LogRedactor]。 */
    private fun logPlayback(message: String) {
        runCatching { Log.i(LogRedactor.PLAYBACK_LOG_TAG, message) }
    }

    private fun logPlaybackWarn(message: String) {
        runCatching { Log.w(LogRedactor.PLAYBACK_LOG_TAG, LogRedactor.redact(message)) }
    }

    override fun setQueue(songs: List<Song>, startIndex: Int) {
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
            var first: CachedUrlRef? = null
            var firstError: String? = null
            // 解析期间用户切了音质：按新音质重解析首曲，别拿旧音质开播却显示新音质
            var landed = false
            while (!landed) {
                val q = qualityFor(songs[index])
                val outcome = resolveCatching(songs[index], q)
                alive(gen) ?: return@launch
                // 音质没在解析窗口被切走才落地；切走了循环按新档重解析
                outcome.takeIf { qualityFor(songs[index]) == q }?.let {
                    first = it.cached?.let { cached -> CachedUrlRef(cached.url) }
                    firstError = it.error
                    landed = true
                }
            }
            queuePending = false
            landQueue(songs, index, gen, first = first, firstError = firstError)
        }
    }

    /** 首曲零等待地址：本地文件直通（SAF Uri 即直链，不联网不解析）；
     * 网络曲只查 UrlResolver 直链缓存（peek 不返回智能离线文件顶替，离线只作联网解析失败兜底）。 */
    private fun immediateFirstUrl(song: Song): CachedUrlRef? =
        song.takeIf { it.isLocalFile() }?.let { local ->
            // 与旧解析路径同口径：本地文件实际音质即所选档位，如实标注
            local.localUriString()?.also {
                updateState {
                    it.copy(
                        actualQuality = qualityFor(local),
                        actualSource = local.source,
                    )
                }
            }?.let { CachedUrlRef(it) }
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
        }?.let { CachedUrlRef(it.url) }

    /** 队列落地：首曲地址已定（快路径同步 / 解析协程回来）后统一走这里。 */
    private fun landQueue(
        songs: List<Song>,
        index: Int,
        gen: Long,
        first: CachedUrlRef?,
        firstError: String?,
    ) {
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

    /** 解析结果：成功带直链，失败带**用户可见的通道明细**（不再吞成 null） */
    private data class ResolveOutcome(
        val cached: com.yieyu.core.player.playback.CachedUrl?,
        val error: String?,
    )

    /** resolve 的包装：CancellationException 必须放行，不能吞掉结构化并发。不套解析总超时；
     * 走全候选序列（UrlResolver 序列口径）。 */
    private suspend fun resolveCatching(
        song: Song,
        quality: AudioQuality,
        force: Boolean = false,
        resumeAfter: ResolveAttempt? = null,
    ): ResolveOutcome = try {
        val resolved = urlResolver.resolve(
            song, quality, force = force, resumeAfter = resumeAfter,
        )
        ResolveOutcome(resolved.also { cached ->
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
        ResolveOutcome(null, e.message ?: "解析失败（${e.javaClass.simpleName}）")
    }

    private data class CachedUrlRef(val url: String)

    override fun play(song: Song, queue: List<Song>) {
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

    // ---------------------------------------------------------------- 队列增删移清

    /** 队列结构变更的统一落点。 */
    private fun rebuildQueuePreservingIntent(newQueue: List<Song>, newIndex: Int) {
        val wantPlay = desiredPlayWhenReady
        setQueue(newQueue, newIndex)
        wantPlay.takeUnless { it }?.let { pause() }
    }

    // 队列结构变更骨架：解析窗口内整队重建，否则增量改 Exo 队列 + 落盘
    private fun applyQueueMutation(
        newQueue: List<Song>,
        newIndex: Int,
        exoAction: () -> Unit,
    ) {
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
    private fun startIfQueueEmpty(snapshot: PlaybackState, song: Song): Unit? =
        snapshot.takeIf {
            it.queue.isEmpty() || it.currentSong == null
        }?.let { play(song) }

    override fun playNext(song: Song) {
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

    override fun enqueue(song: Song) {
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

    /** 列表可见投机预解析（搜索结果等）：只前 1~2 首、计费/省流量口径见 [PrefetchPolicy]。 */
    override fun prefetchCandidates(songs: List<Song>) {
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
                now - lastCandidatePrefetchMs < CANDIDATE_REPEAT_MS) ||
                now - lastCandidatePrefetchMs < CANDIDATE_MIN_INTERVAL_MS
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

    override fun removeFromQueue(index: Int) {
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
    private fun removeNonCurrentFromQueue(
        snapshot: PlaybackState,
        index: Int,
        newQueue: List<Song>,
    ) {
        val newIndex = snapshot.index - (index < snapshot.index).asBit()
        applyQueueMutation(newQueue, newIndex) {
            exoPlayer.takeIf { it.mediaItemCount > index }
                ?.removeMediaItem(index)
        }
    }

    /** 删的是当前曲：播下一首；删的是队尾则按模式绕回队首，单曲循环没有「下一首」概念，
     * 退到上一首。暂停意图保留（删歌不擅自开播）。 */
    private fun removeCurrentFromQueue(
        snapshot: PlaybackState,
        index: Int,
        newQueue: List<Song>,
    ) {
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

    override fun moveInQueue(from: Int, to: Int) {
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

    override fun clearQueue() {
        alive() ?: return
        val snapshot = _state.value
        val current = snapshot.currentSong ?: return
        snapshot.queue.takeIf { it.size > 1 } ?: return
        applyQueueMutation(listOf(current), 0) {
            trimExoQueueToCurrent()
        }
    }

    /** 先删当前曲之后的、再删之前的：当前项本身不动，播放不中断 */
    private fun trimExoQueueToCurrent() {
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

    override fun retryCurrent() {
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

    /** 重试解析落地：代次/当前曲/队列下标逐道守卫，过期结果绝不重建 */
    private suspend fun retryResolve(song: Song, songKey: String, gen: Long) {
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

    /** 手动换源：当前曲换成其他平台版本，队列其余曲目与下标不变，从原进度继续播。走 setQueue 全量重建（解
     * 析窗口/代次守卫现成），进度靠 pendingSeekMs 在首曲落地时带上。 */
    override fun replaceCurrent(song: Song) {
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

    override fun pause() {
        alive() ?: return
        userTouched = true
        desiredPlayWhenReady = false
        exoPlayer.playWhenReady.takeUnless { it }?.let {
            // exo 已停（临时打断暂停中保留意图 / 已暂停）：playWhenReady
            // 不会再变、监听不会触发，必须显式通知策略取消自动续播
            interruptionPausedWithIntent = false
            interruptionController.onUserPause()
        }
        // 暂停不留淡化残量：恢复播放时音量从满开始（曲尾淡出由 ticker 重新算）
        fadeInJob?.cancel()
        setEnvelopeVolume(1f)
        exoPlayer.pause()
        updateState { it.copy(playWhenReady = false, isPlaying = false, isBuffering = false) }
        recordPodcastProgress(
            _state.value.currentSong,
            exoPlayer.currentPosition.coerceAtLeast(0L),
            _state.value.durationMs,
        )
        persist()
        resetSpectrum()
    }

    override fun resume() {
        alive() ?: return
        userTouched = true
        desiredPlayWhenReady = true

        queuePending.takeIf { it }?.let {
            updateState { it.copy(playWhenReady = true, isBuffering = true, error = null) }
            serviceStarter.ensureStarted(foreground = true)
            return
        }
        exoPlayer.mediaItemCount.takeIf { it == 0 }?.let {
            val snapshot = _state.value
            snapshot.queue.takeIf { queue -> queue.isNotEmpty() }
                ?.let { queue ->
                    setQueue(queue, snapshot.index.coerceAtLeast(0))
                }
            return
        }
        exoPlayer.takeIf { it.playbackState == Player.STATE_ENDED }
            ?.seekToDefaultPosition()
        exoPlayer.takeIf { it.playbackState == Player.STATE_IDLE }
            ?.prepare()
        exoPlayer.play()
        serviceStarter.ensureStarted(foreground = true)
        updateState { it.copy(error = null, isCompleted = false, playWhenReady = true) }
    }

    override fun toggle() {
        // 缓冲中 isPlaying=false 但意图是播：按 playWhenReady 判，否则停不下来
        _state.value.playWhenReady.takeIf { it }
            ?.let { pause() } ?: resume()
    }

    /** 开始播的唯一入口：先保证播放服务活着，再推播放状态。顺序不能反：
     * 服务不活时通知栏会是空的（MediaSession 只存在于服务里）。 */
    // IDLE 才 prepare：已 prepare 的队列重复 prepare 会重置加载
    private fun prepareIfIdle() {
        exoPlayer.takeIf { it.playbackState == Player.STATE_IDLE }
            ?.prepare()
    }

    private fun startPlayback() {
        desiredPlayWhenReady = true
        serviceStarter.ensureStarted(foreground = true)
        // 错误后播放器停在 STATE_IDLE：seek 到下一首只改位置不加载，只设 playWhenReady 永远不出声、
        // 界面干转圈。
        prepareIfIdle()
        exoPlayer.playWhenReady = true
        updateState { it.copy(playWhenReady = true) }
    }

    /** 手动切歌放弃旧曲自愈/预热：不取消的话旧曲降档梯子继续打网关，与新曲解析并行（一首歌两条解析链、触发限流），
     * 且 recoveryJob 占着「单一 recovery」名额。 */
    private fun abandonRecoveryForManualMove() {
        recoveryJob?.cancel()
        warmUpJob?.cancel()
    }

    override fun playAt(index: Int) {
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

    override fun setPlayMode(mode: PlayMode) {
        alive() ?: return
        updateState { it.copy(playMode = mode) }
        applyPlayMode(mode)
        persist()
    }

    private fun applyPlayMode(mode: PlayMode) {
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
    private fun moveInPendingQueue(offset: Int): Unit? =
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

    override fun next() {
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

    override fun previous() {
        alive() ?: return
        moveInPendingQueue(-1)?.let { return }
        applyPlayMode(_state.value.playMode)
        abandonRecoveryForManualMove()
        when {
            exoPlayer.currentPosition > RESTART_THRESHOLD_MS -> seekInternal(0L)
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

    /** 曲内 seek 的唯一下发点：波形锚点 + 分析重置与 seek 本身绑死，
     * 漏一处就会出现波形落错桶/响度串段。 */
    private fun seekInternal(targetMs: Long, resetAnalysis: Boolean = true) {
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

    override fun seekTo(positionMs: Long) {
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

    override fun setQuality(quality: AudioQuality) {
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
    private suspend fun applyQualityChange(gen: Long, qGen: Long) {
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

    override fun setEq(
        enabled: Boolean,
        gainsDb: FloatArray,
        presetName: String?,
        customName: String?,
        persist: Boolean,
    ) {
        alive() ?: return
        // EQ 挂在音频抽头的 C 会话上，所以这里只是把参数下发
        val safeGains = gainsDb.map { it.finiteOr(0f) }.toFloatArray()
        spectrumProcessor.setEq(enabled, safeGains)
        // 拖动绘制时每秒几十次下发：只进引擎，落盘等松手 commit，避免写盘抖动
        persist.takeIf { it } ?: return
        persistEffectOptions {
            it.copy(
                eqEnabled = enabled,
                eqGainsDb = safeGains.toList(),
                eqPresetName = presetName,
                eqCustomName = customName,
            )
        }
    }

    override fun setSurround(mode: Int, amount: Float, speedHz: Float) {
        alive() ?: return
        val safeMode = mode.coerceIn(0, 3)
        val safeAmount = amount.finiteCoerceIn(0f, 1f, 0f)
        val safeSpeed = speedHz.finiteOrNull()?.coerceAtLeast(0f) ?: 0f
        spectrumProcessor.setSurround(safeMode, safeAmount, safeSpeed)
        persistEffectOptions {
            it.copy(
                surroundMode = safeMode,
                surroundAmount = safeAmount,
                surroundSpeedHz = safeSpeed,
            )
        }
    }

    override val reverbIrReady: Boolean
        get() = irLoaded

    override fun setReverbMix(dry: Float, wetGain: Float) {
        alive() ?: return
        val safeDry = dry.finiteCoerceIn(0f, 2f, 1f)
        val safeWetGain = wetGain.finiteCoerceIn(0f, 2.4f, 0f)
        spectrumProcessor.setReverbMix(safeDry, safeWetGain)
        persistEffectOptions { it.copy(reverbDry = safeDry, reverbWetGain = safeWetGain) }
    }


    override fun setReverb(preset: Int, wet: Float, irWav: ByteArray?) {
        alive() ?: return
        // 选内置房间 = 切回内置 IR 来源（合成/导入 IR 让位）。IR 在这里读：换房间就该由播放链路负责装载，
        // 不该依赖界面层先读到。
        val irKey = preset.takeIf { it > 0 }?.let { "builtin:$it" } ?: "off"
        val needIr = irKey != lastIrKey
        val wav = when {
            irWav != null -> irWav
            needIr -> ReverbIr.read(appContext, preset)
            else -> null
        }
        Unit.takeIf { needIr || preset <= 0 }?.let {
            irLoaded = wav != null
            lastIrKey = irKey
        }
        spectrumProcessor.setReverb(preset, wet, wav)
        persistEffectOptions {
            it.copy(
                reverbPreset = preset.coerceIn(0, AudioEffectOptions.MAX_REVERB_PRESET),
                reverbWet = wet.finiteCoerceIn(0f, 1f, it.reverbWet),
                irSourceKind = AudioEffectOptions.IR_SOURCE_BUILTIN,
            )
        }
        updateState {
            it.copy(
                irSourceKind = AudioEffectOptions.IR_SOURCE_BUILTIN,
                irLabel = null,
            )
        }
        /* 换房间时把「这间房校准好的干湿量」一起套上（老项目的 mainGain / sendGain）。顺序必须在
         * setReverb 之后：setReverb 会按推子值重算 wetGain，会覆盖掉。 */
        needIr.takeIf { it }?.let {
            ReverbIr.room(preset)?.let { room ->
                spectrumProcessor.setReverbMix(room.dry, room.wet)
                persistEffectOptions { it.copy(reverbDry = room.dry, reverbWetGain = room.wet) }
            }
        }
    }

    /** 只调效果量不换 IR：合成/导入 IR 激活时播放页推子走这里。 */
    override fun setReverbWet(wet: Float) {
        alive() ?: return
        val safeWet = wet.finiteOrNull()?.coerceIn(0f, 1f) ?: return
        spectrumProcessor.setReverb(effectOptions.reverbPreset, safeWet)
        persistEffectOptions { it.copy(reverbWet = safeWet) }
    }

    /** 切换到合成场馆 / 导入 IR（IR 库试听）。 */
    override fun setCustomIr(
        kind: Int,
        synthId: String?,
        importedId: String?,
    ): Boolean {
        alive() ?: return false
        val source = resolveCustomIr(kind, synthId, importedId) ?: return false
        val carrierPreset = CUSTOM_IR_CARRIER_PRESET
        val wet = (source.wetGain / 2.4f).coerceIn(0f, 1f)
        spectrumProcessor.setReverb(carrierPreset, wet, source.wav)
        spectrumProcessor.setReverbMix(source.dry, source.wetGain)
        irLoaded = true
        lastIrKey = source.irKey
        persistEffectOptions {
            it.copy(
                reverbPreset = carrierPreset,
                reverbWet = wet,
                reverbDry = source.dry,
                reverbWetGain = source.wetGain,
                irSourceKind = kind,
                // 只更新本次来源对应的身份字段，另一来源的记录保留
                irSynthId = listOf(it.irSynthId, synthId)[
                    (kind == AudioEffectOptions.IR_SOURCE_SYNTH).asBit()
                ],
                irImportedId = listOf(it.irImportedId, importedId)[
                    (kind == AudioEffectOptions.IR_SOURCE_IMPORTED).asBit()
                ],
                irImportedName = source.label.takeIf {
                    kind == AudioEffectOptions.IR_SOURCE_IMPORTED
                } ?: it.irImportedName,
            )
        }
        updateState { it.copy(irSourceKind = kind, irLabel = source.label) }
        return true
    }

    /** 已解析的自定义 IR：wav + 显示名 + 干湿校准 + 身份键（换身份才重装判据） */
    private class CustomIrSource(
        val wav: ByteArray,
        val label: String,
        val dry: Float,
        val wetGain: Float,
        val irKey: String,
    )

    /** 按来源解析自定义 IR；解析不到返回 null，当前混响原样保留 */
    private fun resolveCustomIr(
        kind: Int,
        synthId: String?,
        importedId: String?,
    ): CustomIrSource? = when (kind) {
        AudioEffectOptions.IR_SOURCE_SYNTH -> {
            val venue = IrLibrary.venue(synthId) ?: return null
            CustomIrSource(
                wav = IrLibrary.synthWavBytes(venue),
                label = venue.label,
                dry = venue.dry,
                wetGain = venue.wetGain,
                irKey = "synth:$synthId",
            )
        }
        AudioEffectOptions.IR_SOURCE_IMPORTED -> {
            val entry = IrLibraryStore.entry(appContext, importedId) ?: return null
            val wav = IrLibraryStore.read(appContext, importedId) ?: return null
            CustomIrSource(
                wav = wav,
                label = entry.name,
                dry = 1.0f,
                wetGain = 0.9f,
                irKey = "imported:$importedId",
            )
        }
        else -> null
    }

    /** IR 来源显示名（合成取场馆名、导入取存的名字、内置为 null） */
    private fun irLabelOf(options: AudioEffectOptions): String? =
        when (options.irSourceKind) {
            AudioEffectOptions.IR_SOURCE_SYNTH ->
                IrLibrary.venue(options.irSynthId)?.label
            AudioEffectOptions.IR_SOURCE_IMPORTED -> options.irImportedName
            else -> null
        }


    /** 头追空间音频：可用时才启动传感器。传感器线程只做数学 + 一次 JNI 下发（见 HeadTracker），
     * 音频线程不受影响。 */
    override fun setHiresTarget(targetRate: Int) {
        alive() ?: return
        // 只认约定的两档，任意正值（如 500k）会让 sink 打开失败
        val next = when (targetRate) { 96_000, 192_000 -> targetRate else -> 0 }
        persistEffectOptions { it.copy(hiresTarget = next) }
        // 直通期间升频被旁路钉在 0：只记意图，退出直通时 applyBitPerfect 恢复
        bitPerfectActive.takeUnless { it } ?: return
        next.takeUnless { it == hiresProcessor.targetRate } ?: return
        hiresProcessor.targetRate = next
        alive()?.let {
            // 触发一次管道重建：seek 到当前位置，AudioSink 会重新 configure
            exoPlayer.seekTo(exoPlayer.currentPosition.coerceAtLeast(0L))
        }
    }

    // ---------------------------------------------------------------- USB DAC 直通 / DoP

    override fun setUsbBitPerfect(enabled: Boolean) {
        alive() ?: return
        persistEffectOptions { it.copy(usbBitPerfectEnabled = enabled) }
        applyBitPerfect(rebuildPipeline = true)
    }

    override fun setDopEnabled(enabled: Boolean) {
        alive() ?: return
        persistEffectOptions { it.copy(dopEnabled = enabled) }
        refreshBitPerfectState()
        // 当前曲是 DSD 时格式（PCM/DoP 载波）要重建才切换；非 DSD 下一首自然生效
        Unit.takeIf {
            currentSongIsDsd() && !queuePending &&
                exoPlayer.mediaItemCount > 0
        }?.let { rebuildCurrent() }
    }

    /** DAC 插拔/能力变化：更新设备并重新判定；生效状态翻转时重建管道 */
    private fun onUsbDacChanged(
        capability: UsbDacCapability?,
        info: AudioDeviceInfo?,
    ) {
        usbDac = capability
        usbDacInfo = info
        alive()?.let { applyBitPerfect(rebuildPipeline = true) }
    }

    /** 直通落地的唯一下发点：旁路开关、路由偏好、增益/音量钉位、状态刷新。生效 = 开关开且 DAC 在场；
     * 无设备时全部不旁路（不为不存在的 DAC 降级外放/耳机），界面显示未生效。 */
    private fun applyBitPerfect(rebuildPipeline: Boolean) {
        val active = effectOptions.usbBitPerfectEnabled && usbDac != null
        val wasActive = bitPerfectActive
        bitPerfectActive = active
        spectrumProcessor.bypassEffects = active
        spatialProcessor.bypass = active
        personalHrtfProcessor.bypass = active
        balanceProcessor.bypass = active
        processorChain.setBypass(active)
        hiresProcessor.targetRate = listOf(effectOptions.hiresTarget, 0)[active.asBit()]
        runCatching {
            exoPlayer.setPreferredAudioDevice(usbDacInfo.takeIf { active })
        }
        active.takeIf { it }?.let {
            // 淡化包络清零：退出直通时不残留半路音量
            fadeInJob?.cancel()
            envelopeVolume = 1f
        }
        applyGainChain()
        applyVolume()
        refreshBitPerfectState()
        Unit.takeIf {
            rebuildPipeline && wasActive != active && !isReleased &&
                !queuePending && exoPlayer.mediaItemCount > 0
        } ?: return
        Unit.takeIf { effectOptions.dopEnabled && currentSongIsDsd() }
            ?.let {
                // DSD 格式可能在 PCM/DoP 间切换，必须重建源（seek 不换 Extractor 格式）
                rebuildCurrent()
            } ?: exoPlayer.seekTo(
            // seek 到当前位置触发管道重建：旁路处理器的 configure(NOT_SET) 才生效
            exoPlayer.currentPosition.coerceAtLeast(0L),
        )
    }

    private fun currentSongIsDsd(): Boolean {
        val song = _state.value.currentSong ?: return false
        return lastDsdSongKey == keyOf(song)
    }

    /** Extractor 解析到 DSD 流时回调（Loader 线程）：记录流信息供状态显示，
     * 并按「DoP 意图 + 直通生效 + DAC 报告载波率/24bit + 系统版本」判定。 */
    private fun decideDop(info: DsdStreamInfo): Boolean {
        lastDsdInfo = info
        lastDsdSongKey = _state.value.currentSong?.let { keyOf(it) }
        refreshBitPerfectState()
        effectOptions.dopEnabled.takeIf { it } ?: return false
        return BitPerfectLogic.dopAvailability(
            bitPerfectActive = bitPerfectActive,
            device = usbDac,
            carrierRate = info.dopCarrierRate,
            sdkInt = UsbDacMonitor.sdkInt,
        ).first
    }

    /** 组装直通状态进 PlaybackState（设备/格式/开关任一变化都走这里） */
    private fun refreshBitPerfectState() {
        alive() ?: return
        val carrierRate = lastDsdInfo?.dopCarrierRate
            ?.takeIf { currentSongIsDsd() }
        val next = BitPerfectLogic.state(
            enabled = effectOptions.usbBitPerfectEnabled,
            dopEnabled = effectOptions.dopEnabled,
            device = usbDac,
            output = probeFormat,
            dopCarrierRate = carrierRate,
            sdkInt = UsbDacMonitor.sdkInt,
        )
        next.takeUnless { it == _state.value.bitPerfect }
            ?.let { updateState { state -> state.copy(bitPerfect = it) } }
    }

    override fun setHrtf(enabled: Boolean): Boolean {
        alive() ?: return false
        val ok = spectrumProcessor.setHrtf(enabled)
        // 传感器与头部追踪共用：头追还开着就不能注销
        listOf(
            headTracker::stop,
            headTracker::start,
        )[(ok && enabled).asBit()]
            .takeIf { (ok && enabled) || !headTrackingOn }
            ?.invoke()
        // 只持久化意图：重启不自动开（传感器/耳机状态每次不同），界面靠 hrtfPendingRestore 提示手动打开；
        // 开成功/主动关掉后提示消失。开失败（不可用）不记意图——记了也只会每次启动都提示一个开不了的开关。
        val actuallyOn = enabled && ok
        persistEffectOptions { it.copy(hrtfWanted = actuallyOn) }
        updateState {
            it.copy(hrtfEnabled = actuallyOn, hrtfPendingRestore = false)
        }
        return ok
    }

    override fun setHrtfListener(values: FloatArray) {
        alive() ?: return
        values.takeIf {
            it.size >= 9 && it.all { value -> value.isFinite() }
        }?.let { spectrumProcessor.setHrtfListener(it) }
    }





    override fun setVinyl(
        enabled: Boolean,
        amount: Float,
        tube: Boolean,
        noise: Boolean,
        wow: Boolean,
    ) {
        alive() ?: return
        val safeAmount = amount.finiteCoerceIn(0f, 1f, 0f)
        spectrumProcessor.setVinyl(enabled, safeAmount, tube, noise, wow)
        persistEffectOptions {
            it.copy(
                vinylEnabled = enabled,
                vinylAmount = safeAmount,
                vinylTube = tube,
                vinylNoise = noise,
                vinylWow = wow,
            )
        }
    }

    override fun setGain(gain: Float) {
        alive() ?: return
        // NaN 过 coerceIn 还是 NaN，乘到每个样本上就是整首静音/爆音
        val safe = gain.finiteOr(1f)
        val clamped = safe.coerceIn(SpectrumAudioProcessor.MIN_GAIN, SpectrumAudioProcessor.MAX_GAIN)
        masterGain = clamped
        applyGainChain()
        updateState { it.copy(gain = clamped) }
        // 主增益以音效偏好为准落盘：播放快照只在有队列时写，
        // 空队列时改增益以前存不下、重启就回 100%
        persistEffectOptions { it.copy(masterGain = clamped) }
        persist()
    }

    /** 主增益 + 响度增益的唯一下发点。以前 allowSampleModification 从未置 true，主增益是死设置；
     * 现在主增益偏离 1 或响度均衡开着时才允许改样本，两者都关时逐字节直通。 */
    private fun applyGainChain() {
        bitPerfectActive.takeIf { it }?.let {
            // 直通：增益钉 1.0 且不许改样本（主增益/响度/听力上限全部旁路，
            // 界面明示听力上限同时失效）。增益契约 gain<=0/NaN 回退 1.0 在此恒满足。
            spectrumProcessor.gain = 1f
            spectrumProcessor.allowSampleModification = false
            return
        }
        val loudnessDb = listOf(0f, loudnessGainDbCurrent)[
            featureOptions.loudnessEnabled.asBit()
        ]
        val totalGain = masterGain * PlaybackFeatureMath.dbToGain(loudnessDb)
        // 听力保护封顶在唯一下发点强制：主增益/响度怎么调都绕不过上限；
        // 上限开着时必须允许改样本，否则封顶增益下发了也不生效（假封顶）
        spectrumProcessor.gain = com.yieyu.core.domain.util.HearingCare
            .cappedTotalGain(
                totalGain,
                featureOptions.hearingCapEnabled,
                featureOptions.hearingCapDb,
            )
        spectrumProcessor.allowSampleModification =
            masterGain != 1f || featureOptions.loudnessEnabled ||
                featureOptions.hearingCapEnabled
    }

    /** 音效参数改动统一落盘：setter 下发 native 的同时写偏好，重启按此恢复 */
    private fun persistEffectOptions(transform: (AudioEffectOptions) -> AudioEffectOptions) {
        // 以持久层最新值为基底（同 persistFeatureOptions）：备份 OVERWRITE
        // 恢复是直写偏好的，用播放器缓存整表覆盖会把刚恢复的音效抹回旧值
        effectOptions = transform(audioEffectSettings.options()).normalized()
        audioEffectSettings.update(effectOptions)
    }

    /** 冷启动恢复音效（init 里、第一次 prepare 之前调用）。顺序：
     * 主增益（init 已 applyGainChain）→ EQ → 混响房间 → 干/湿双音量→ 环绕 → Vinyl → Hi-Res。 */
    private fun restoreAudioEffects() {
        val options = effectOptions
        setEq(
            options.eqEnabled,
            options.eqGainsDb.toFloatArray(),
            options.eqPresetName,
            options.eqCustomName,
        )
        // 合成/导入 IR 恢复：先装 IR（套校准干湿），再下发用户存的效果量与干/湿覆盖校准值。IR 解析不到（文
        // 件被删等）如实回退内置载体房间，不假装自定义 IR 还在。
        val restored = options.irSourceKind
            .takeIf { it != AudioEffectOptions.IR_SOURCE_BUILTIN }
            ?.let {
                setCustomIr(it, options.irSynthId, options.irImportedId)
            } == true
        restored.takeIf { it }?.let {
            setReverbWet(options.reverbWet)
            setReverbMix(options.reverbDry, options.reverbWetGain)
        } ?: options.reverbPreset.takeIf { it != 0 }?.let {
            setReverb(it, options.reverbWet)
            setReverbMix(options.reverbDry, options.reverbWetGain)
        }
        setSurround(options.surroundMode, options.surroundAmount, options.surroundSpeedHz)
        setVocal(options.vocalMode, options.vocalStrength)
        setMultiband(
            options.multibandEnabled,
            options.multibandPreset,
            options.multibandGainDb,
            options.multibandThresholdDb,
            options.multibandRatio,
            options.multibandExciter,
        )
        setExpander(
            options.expanderEnabled,
            options.expanderMode,
            options.expanderThresholdDb,
            options.expanderRatio,
            options.expanderAttackMs,
            options.expanderReleaseMs,
        )
        setAir(options.airEnabled, options.airAmount)
        setRoomEq(
            options.roomEqEnabled,
            options.roomEqProfileName,
            options.roomEqGainsDb,
            options.roomEqStrength,
        )
        setHeadphoneEq(
            options.headphoneEqEnabled,
            options.headphoneProfile,
            options.headphoneStrength,
        )
        setCrossfeed(options.crossfeedStrength)
        setOrbit8d(
            options.orbit8dEnabled, options.orbit8dSpeedHz, options.orbit8dStrength,
        )
        setChannelBalance(
            options.channelBalance,
            MonoMode.fromOrdinal(options.monoMode),
        )
        setRestore(
            options.declipEnabled, options.declipStrength,
            options.denoiseEnabled, options.denoiseStrength,
        )
        setVinyl(
            options.vinylEnabled,
            options.vinylAmount,
            options.vinylTube,
            options.vinylNoise,
            options.vinylWow,
        )
        hiresProcessor.targetRate = listOf(options.hiresTarget, 0)[
            options.usbBitPerfectEnabled.asBit()
        ]
        // 个人 HRTF 档案按持久化恢复（头追不自动开传感器，见字段注释）；
        // 空间链合成一次：手动锚点 + 个人 HRTF 独占 ITD/头影的剥离就位
        applySpatialChain()
    }

    private fun persistFeatureOptions(transform: (PlaybackOptions) -> PlaybackOptions) {
        // 以持久层最新值为基底：设置页有几个开关是直写偏好的，
        // 用缓存的 featureOptions 整表覆盖会把它们（及车载歌词/省流量）抹回旧值
        featureOptions = transform(playbackSettings.options()).normalized()
        playbackSettings.update(featureOptions)
    }

    /** 倍速（保调）+ 变调一起下发：Media3 Sonic 做时间拉伸/音高搬移 */
    private fun applyPlaybackParameters() {
        runCatching {
            exoPlayer.playbackParameters = PlaybackParameters(
                featureOptions.speed,
                PlaybackFeatureMath.pitchRatio(featureOptions.pitchSemitones),
            )
        }
    }

    override fun setSpeed(speed: Float) {
        alive() ?: return
        persistFeatureOptions { it.copy(speed = speed) }
        applyPlaybackParameters()
        updateState { it.copy(speed = featureOptions.speed) }
    }

    /** 瞬时倍速：不写 featureOptions/偏好，只改 ExoPlayer 参数（音频链
     * applyPlaybackParameters 会把 speed 分发给 Sonic/声码器，保调不变）。 */
    override fun setSpeedTransient(speed: Float) {
        alive() ?: return
        val clamped = speed.coerceIn(0.5f, 2.0f)
        runCatching {
            exoPlayer.playbackParameters = PlaybackParameters(
                clamped,
                PlaybackFeatureMath.pitchRatio(featureOptions.pitchSemitones),
            )
        }
        updateState { it.copy(speed = clamped) }
    }

    override fun setPitchSemitones(semitones: Int) {
        alive() ?: return
        persistFeatureOptions { it.copy(pitchSemitones = semitones) }
        applyPlaybackParameters()
        updateState { it.copy(pitchSemitones = featureOptions.pitchSemitones) }
    }

    override fun setCrossfadeMs(ms: Int) {
        alive() ?: return
        persistFeatureOptions { it.copy(crossfadeMs = ms) }
        featureOptions.crossfadeMs.takeIf { it <= 0 }?.let {
            fadeInJob?.cancel()
            setEnvelopeVolume(1f)
        }
        updateState { it.copy(crossfadeMs = featureOptions.crossfadeMs) }
    }

    override fun setGaplessEnabled(enabled: Boolean) {
        alive() ?: return
        persistFeatureOptions { it.copy(gaplessEnabled = enabled) }
        updateState { it.copy(gaplessEnabled = enabled) }
        enabled.takeIf { it }?.let { prefetchAhead() }
    }

    override fun setLoudness(enabled: Boolean, targetDb: Float) {
        alive() ?: return
        persistFeatureOptions { it.copy(loudnessEnabled = enabled, loudnessTargetDb = targetDb) }
        loudnessGainDbCurrent = listOf(loudnessGainDbCurrent, 0f)[(!enabled).asBit()]
        applyGainChain()
        updateState {
            it.copy(
                loudnessEnabled = featureOptions.loudnessEnabled,
                loudnessTargetDb = featureOptions.loudnessTargetDb,
                loudnessGainDb = loudnessGainDbCurrent.takeIf { enabled },
            )
        }
    }

    override fun setHearingCap(enabled: Boolean, capDb: Float) {
        alive() ?: return
        persistFeatureOptions {
            it.copy(hearingCapEnabled = enabled, hearingCapDb = capDb)
        }
        applyGainChain()
        updateState {
            it.copy(
                hearingCapEnabled = featureOptions.hearingCapEnabled,
                hearingCapDb = featureOptions.hearingCapDb,
            )
        }
    }

    /** 人声（伴奏/增强）：下发处理器 + 持久化音效偏好。未启用过时原唱零延迟；
     * 启用后常驻约 46ms 延迟线（见 audio_engine.h），歌词时钟不补偿（小于 tick 与行粒度）。 */
    override fun setVocal(mode: Int, strength: Float) {
        alive() ?: return
        val safeMode = mode.coerceIn(0, 2)
        val safeStrength = strength.finiteCoerceIn(0f, 1f, 0.8f)
        spectrumProcessor.setVocal(safeMode, safeStrength)
        persistEffectOptions { it.copy(vocalMode = safeMode, vocalStrength = safeStrength) }
        updateState { it.copy(vocalMode = safeMode, vocalStrength = safeStrength) }
    }

    /** 耳机校正 EQ：下发处理器 + 持久化音效偏好。型号 id 越界时钳到目录范围（native 另有拒绝兜底，
     * 不会假开错型号）。 */
    override fun setHeadphoneEq(enabled: Boolean, profile: Int, strength: Float) {
        alive() ?: return
        val safeProfile = profile.coerceIn(
            0,
            com.yieyu.core.nativebridge.NativeHeadphoneEq.PROFILES.lastIndex,
        )
        val safeStrength = strength.finiteCoerceIn(0f, 1f, 1f)
        spectrumProcessor.setHeadphoneEq(enabled, safeProfile, safeStrength)
        persistEffectOptions {
            it.copy(
                headphoneEqEnabled = enabled,
                headphoneProfile = safeProfile,
                headphoneStrength = safeStrength,
            )
        }
        updateState {
            it.copy(
                headphoneEqEnabled = enabled,
                headphoneProfile = safeProfile,
                headphoneStrength = safeStrength,
            )
        }
    }

    /** 四段压缩 + 激励器：下发处理器 + 持久化音效偏好。参数先经 NativeMultiband.Params
     * .normalized 钳制（非有限回退平坦）， preset 只做高亮标记，声音由显式参数决定。 */
    override fun setMultiband(
        enabled: Boolean,
        preset: Int,
        gainDb: List<Float>,
        thresholdDb: List<Float>,
        ratio: List<Float>,
        exciter: Float,
    ) {
        alive() ?: return
        val safePreset = preset.coerceIn(0, AudioEffectOptions.MULTIBAND_PRESET_CUSTOM)
        val params = NativeMultiband.Params(
            gainDb = gainDb,
            thresholdDb = thresholdDb,
            ratio = ratio,
            exciter = exciter,
        ).normalized()
        spectrumProcessor.setMultiband(enabled, params)
        persistEffectOptions {
            it.copy(
                multibandEnabled = enabled,
                multibandPreset = safePreset,
                multibandGainDb = params.gainDb,
                multibandThresholdDb = params.thresholdDb,
                multibandRatio = params.ratio,
                multibandExciter = params.exciter,
            )
        }
        updateState {
            it.copy(
                multibandEnabled = enabled,
                multibandPreset = safePreset,
                multibandGainDb = params.gainDb,
                multibandThresholdDb = params.thresholdDb,
                multibandRatio = params.ratio,
                multibandExciter = params.exciter,
            )
        }
    }

    /** 动态范围扩展器：下发处理器 + 持久化音效偏好。参数先经 NativeExpander.Params.
     * normalized 钳制（非有限回退默认）。挂在 EQ 后、多段压缩前，与多段压缩可共存但方向相反（界面标注）。 */
    override fun setExpander(
        enabled: Boolean,
        mode: Int,
        thresholdDb: Float,
        ratio: Float,
        attackMs: Float,
        releaseMs: Float,
    ) {
        alive() ?: return
        val params = NativeExpander.Params(
            mode = mode,
            thresholdDb = thresholdDb,
            ratio = ratio,
            attackMs = attackMs,
            releaseMs = releaseMs,
        ).normalized()
        spectrumProcessor.setExpander(enabled, params)
        persistEffectOptions {
            it.copy(
                expanderEnabled = enabled,
                expanderMode = params.mode,
                expanderThresholdDb = params.thresholdDb,
                expanderRatio = params.ratio,
                expanderAttackMs = params.attackMs,
                expanderReleaseMs = params.releaseMs,
            )
        }
        updateState {
            it.copy(
                expanderEnabled = enabled,
                expanderMode = params.mode,
                expanderThresholdDb = params.thresholdDb,
                expanderRatio = params.ratio,
                expanderAttackMs = params.attackMs,
                expanderReleaseMs = params.releaseMs,
            )
        }
    }

    /** 空气感激励：下发处理器 + 持久化。挂多段压缩后、混响前，谐波先生成再进空间效果。 */
    override fun setAir(enabled: Boolean, amount: Float) {
        alive() ?: return
        val safeAmount = amount.finiteCoerceIn(0f, 1f, 0.5f)
        spectrumProcessor.setAir(enabled, safeAmount)
        persistEffectOptions { it.copy(airEnabled = enabled, airAmount = safeAmount) }
        updateState { it.copy(airEnabled = enabled, airAmount = safeAmount) }
    }

    /** 房间声学修正 EQ：下发处理器（强度缩放后的曲线）+ 持久化。原始曲线与强度分开存，拖强度推子不改测量结果本身；
     * 增益钳在 -12..+6dB（防爆音限幅，与 RoomCorrection 一致）。 */
    override fun setRoomEq(
        enabled: Boolean,
        profileName: String?,
        gainsDb: List<Float>,
        strength: Float,
    ) {
        alive() ?: return
        val safeStrength = strength.finiteCoerceIn(0f, 1f, 1f)
        val safeGains = List(AudioEffectOptions.EQ_BAND_COUNT) { index ->
            val db = gainsDb.getOrNull(index) ?: 0f
            db.finiteCoerceIn(-12f, 6f, 0f)
        }
        spectrumProcessor.setRoomEq(
            enabled,
            FloatArray(safeGains.size) { safeGains[it] * safeStrength },
        )
        persistEffectOptions {
            it.copy(
                roomEqEnabled = enabled,
                roomEqProfileName = profileName,
                roomEqGainsDb = safeGains,
                roomEqStrength = safeStrength,
            )
        }
        updateState {
            it.copy(
                roomEqEnabled = enabled,
                roomEqProfileName = profileName,
                roomEqStrength = safeStrength,
            )
        }
    }

    /** 高质量变速/变调开关：链内路由 Sonic ↔ 相位声码器，立即生效。进度公式两条路一致，切换不跳进度；
     * 听感延迟差约 93ms（44.1k）。 */
    override fun setHqStretch(enabled: Boolean) {
        alive() ?: return
        processorChain.setHqEnabled(enabled)
        persistFeatureOptions { it.copy(hqStretch = enabled) }
        updateState { it.copy(hqStretch = enabled) }
    }

    /** Crossfeed 串音：下发处理器 + 持久化音效偏好 */
    override fun setCrossfeed(strength: Float) {
        alive() ?: return
        val safeStrength = strength.finiteCoerceIn(0f, 1f, 0f)
        spectrumProcessor.setCrossfeed(safeStrength)
        persistEffectOptions { it.copy(crossfeedStrength = safeStrength) }
        updateState { it.copy(crossfeedStrength = safeStrength) }
    }

    /** 8D 旋转：下发处理器 + 持久化音效偏好 */
    override fun setOrbit8d(enabled: Boolean, speedHz: Float, strength: Float) {
        alive() ?: return
        val safeSpeed = speedHz.finiteCoerceIn(0.02f, 0.5f, 0.08f)
        val safeStrength = strength.finiteCoerceIn(0f, 1f, 0.8f)
        spectrumProcessor.setOrbit8d(enabled, safeSpeed, safeStrength)
        persistEffectOptions {
            it.copy(
                orbit8dEnabled = enabled,
                orbit8dSpeedHz = safeSpeed,
                orbit8dStrength = safeStrength,
            )
        }
        updateState {
            it.copy(
                orbit8dEnabled = enabled,
                orbit8dSpeedHz = safeSpeed,
                orbit8dStrength = safeStrength,
            )
        }
    }

    /** 相位/电平分析快照：直通抽头，UI 节流调用 */
    override fun analyzerSnapshot(): com.yieyu.core.nativebridge.AnalyzerSnapshot? =
        alive()?.let { spectrumProcessor.analyzeStereo() }

    /** 空间声场手动定位：下发处理器（逐采样平滑，拖动跟手无拉链噪声）。persist=false 是拖动预览不落盘，
     * 松手提交时落盘。 */
    override fun setSpatialPlacement(
        enabled: Boolean,
        x: Float,
        y: Float,
        persist: Boolean,
    ) {
        alive() ?: return
        val safeX = x.finiteCoerceIn(-1f, 1f, 0f)
        val safeY = y.finiteCoerceIn(-1f, 1f, 0f)
        spatialState = SpatialPlacementState(enabled, safeX, safeY)
        persist.takeIf { it }
            ?.let { spatialPlacementStore.save(spatialState) }
        applySpatialChain()
        updateState {
            it.copy(spatialEnabled = enabled, spatialX = safeX, spatialY = safeY)
        }
    }

    /** 声场链唯一合成点：手动锚点 × 头部追踪相对方位 → 空间处理器参数，
     * 相对方位 → 个人 HRTF 处理器。任何一侧变化都走这里，不许各 setter 直写处理器互相覆盖。 */
    private fun applySpatialChain() {
        val options = effectOptions
        val result = HeadTrackingLogic.solveSpatialChain(
            manualEnabled = spatialState.enabled,
            manualX = spatialState.x,
            manualY = spatialState.y,
            headTrackingEnabled = headTrackingOn,
            headYawRad = smoothedHeadYawRad,
            sensitivity = headTrackingSensitivity,
            personalHrtfOwnsBinaural = options.personalHrtfEnabled,
        )
        spatialProcessor.setParams(result.params)
        personalHrtfProcessor.setConfig(
            enabled = options.personalHrtfEnabled,
            profile = listOf(
                PersonalHrtfProfile.GENERIC,
                PersonalHrtfProfile(
                    headCircumferenceCm = options.personalHrtfHeadCircumferenceCm,
                    earHeightMm = options.personalHrtfEarHeightMm,
                    earWidthMm = options.personalHrtfEarWidthMm,
                ),
            )[options.personalHrtfAbPersonal.asBit()],
            azimuthRad = result.azimuthRad,
        )
    }

    override fun setHeadTracking(enabled: Boolean, sensitivity: Float): Boolean {
        alive() ?: return false
        headTrackingSensitivity = HeadTrackingLogic.clampSensitivity(sensitivity)
        enabled.takeIf { it && !headTracker.available }?.let {
            // 无传感器如实不可用：不记意图、不假装开启
            headTrackingOn = false
            persistEffectOptions {
                it.copy(
                    headTrackingWanted = false,
                    headTrackingSensitivity = headTrackingSensitivity,
                )
            }
            updateState {
                it.copy(
                    headTrackingEnabled = false,
                    headTrackingAvailable = false,
                    headTrackingPendingRestore = false,
                    headTrackingSensitivity = headTrackingSensitivity,
                )
            }
            applySpatialChain()
            return false
        }
        val wasOn = headTrackingOn
        headTrackingOn = enabled
        // 开启即校准：当前朝向为正前，平滑器归零不跳变。
        // 已开着时重复调用（调灵敏度）不重新校准、不重启传感器。
        enabled.takeIf { it && !wasOn }?.let {
            headYawSmoother.reset()
            smoothedHeadYawRad = 0f
            lastHeadPoseNanos = 0L
            _headYawDegrees.value = 0f
            headTracker.start()
            headTracker.recalibrate()
        } ?: enabled.takeIf {
            !it && wasOn && !_state.value.hrtfEnabled
        }?.let {
            // 关且 Steam HRTF 也没在用传感器：注销，零耗电
            headTracker.stop()
            smoothedHeadYawRad = 0f
            _headYawDegrees.value = 0f
        }
        persistEffectOptions {
            it.copy(
                headTrackingWanted = enabled,
                headTrackingSensitivity = headTrackingSensitivity,
            )
        }
        applySpatialChain()
        updateState {
            it.copy(
                headTrackingEnabled = enabled,
                headTrackingAvailable = headTracker.available,
                headTrackingPendingRestore = false,
                headTrackingSensitivity = headTrackingSensitivity,
            )
        }
        return enabled
    }

    override fun calibrateHeadTracking() {
        alive() ?: return
        headTrackingOn.takeIf { it } ?: return
        headTracker.recalibrate()
        headYawSmoother.reset()
        smoothedHeadYawRad = 0f
        _headYawDegrees.value = 0f
        applySpatialChain()
    }

    override fun setPersonalHrtf(
        enabled: Boolean,
        abPersonal: Boolean,
        headCircumferenceCm: Float,
        earHeightMm: Float,
        earWidthMm: Float,
        persist: Boolean,
    ) {
        alive() ?: return
        val profile = PersonalHrtfProfile(
            headCircumferenceCm, earHeightMm, earWidthMm,
        ).normalized()
        val transform: (AudioEffectOptions) -> AudioEffectOptions = {
            it.copy(
                personalHrtfEnabled = enabled,
                personalHrtfAbPersonal = abPersonal,
                personalHrtfHeadCircumferenceCm = profile.headCircumferenceCm,
                personalHrtfEarHeightMm = profile.earHeightMm,
                personalHrtfEarWidthMm = profile.earWidthMm,
            )
        }
        persist.takeIf { it }?.let { persistEffectOptions(transform) }
            ?: run {
                // 拖滑杆预览：只改内存快照下发，不落盘（松手 persist=true 提交）
                effectOptions = transform(effectOptions).normalized()
            }
        applySpatialChain()
        updateState {
            it.copy(
                personalHrtfEnabled = enabled,
                personalHrtfAbPersonal = abPersonal,
                personalHrtfHeadCircumferenceCm = profile.headCircumferenceCm,
                personalHrtfEarHeightMm = profile.earHeightMm,
                personalHrtfEarWidthMm = profile.earWidthMm,
            )
        }
    }

    /** 播放流量计量（Loader 线程回调）：归因到实际在播的平台 */
    private fun recordPlaybackBytes(bytes: Long) {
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

    /** 修复（去削波+降噪）：下发处理器 + 持久化音效偏好 */
    override fun setRestore(
        declipEnabled: Boolean,
        declipStrength: Float,
        denoiseEnabled: Boolean,
        denoiseStrength: Float,
    ) {
        alive() ?: return
        val safeDeclip = declipStrength.finiteCoerceIn(0f, 1f, 0.7f)
        val safeDenoise = denoiseStrength.finiteCoerceIn(0f, 1f, 0.5f)
        spectrumProcessor.setRestore(
            declipEnabled, safeDeclip, denoiseEnabled, safeDenoise,
        )
        persistEffectOptions {
            it.copy(
                declipEnabled = declipEnabled,
                declipStrength = safeDeclip,
                denoiseEnabled = denoiseEnabled,
                denoiseStrength = safeDenoise,
            )
        }
        updateState {
            it.copy(
                declipEnabled = declipEnabled,
                declipStrength = safeDeclip,
                denoiseEnabled = denoiseEnabled,
                denoiseStrength = safeDenoise,
            )
        }
    }

    /** 首尾静音裁剪开关：持久化；裁剪动作在 featureTicker 里按检测结果执行 */
    override fun setSilenceTrim(enabled: Boolean) {
        alive() ?: return
        persistFeatureOptions { it.copy(silenceTrimEnabled = enabled) }
        updateState { it.copy(silenceTrimEnabled = enabled) }
    }

    // ---------------------------------------------------------------- 平衡/单耳/播客/倒放

    /** 左右平衡 + 单耳混音：下发处理器（下一块缓冲生效）+ 持久化音效偏好 */
    override fun setChannelBalance(balance: Float, monoMode: MonoMode) {
        alive() ?: return
        balanceProcessor.set(balance, monoMode)
        val safeBalance = balanceProcessor.balance
        persistEffectOptions {
            it.copy(channelBalance = safeBalance, monoMode = monoMode.ordinal)
        }
        updateState { it.copy(channelBalance = safeBalance, monoMode = monoMode) }
    }

    /** 播客模式开关：跳过静音立即下发；开播客顺带开高质量变速（人声倍速保清晰，之后用户可单独关，
     * 关播客不回滚倍速设置）。开/关都刷新当前曲的书签/章节展示（关时清空，不留旧数据冒充）。 */
    override fun setPodcastMode(enabled: Boolean, skipSilence: Boolean) {
        alive() ?: return
        persistFeatureOptions {
            it.copy(podcastMode = enabled, podcastSkipSilence = skipSilence)
        }
        applySkipSilence()
        updateState { it.copy(podcastMode = enabled, podcastSkipSilence = skipSilence) }
        enabled.takeIf { it && !featureOptions.hqStretch }
            ?.let { setHqStretch(true) }
        refreshPodcastStateForCurrent()
    }

    /** 跳过静音唯一下发点：只在播客模式下生效，听歌时不跳 */
    private fun applySkipSilence() {
        runCatching {
            exoPlayer.skipSilenceEnabled =
                featureOptions.podcastMode && featureOptions.podcastSkipSilence
        }
    }

    // 播客动作只认「播客模式开 + 当前本地曲」，其余一律不动作
    private fun podcastLocalSong(song: Song? = _state.value.currentSong): Song? =
        song?.takeIf { featureOptions.podcastMode && it.isLocalFile() }

    override fun addPodcastBookmark(note: String): Boolean {
        alive() ?: return false
        val song = podcastLocalSong() ?: return false
        val added = podcastStore.addBookmark(
            song, exoPlayer.currentPosition.coerceAtLeast(0L), note,
        )
        added.takeIf { it }?.let { refreshPodcastStateForCurrent() }
        return added
    }

    override fun removePodcastBookmark(positionMs: Long) {
        val song = _state.value.currentSong ?: return
        podcastStore.removeBookmark(song.id, positionMs)
        refreshPodcastStateForCurrent()
    }

    override fun addPodcastChapter(title: String): Boolean {
        alive() ?: return false
        val song = podcastLocalSong() ?: return false
        val added = podcastStore.addChapter(
            song,
            exoPlayer.currentPosition.coerceAtLeast(0L),
            title,
            embedded = _state.value.podcastChapters.filter { it.embedded },
        )
        added.takeIf { it }?.let { refreshPodcastStateForCurrent() }
        return added
    }

    override fun seekToChapter(startMs: Long) = seekTo(startMs)

    override fun removePodcastChapter(startMs: Long) {
        val song = _state.value.currentSong ?: return
        podcastStore.removeChapter(song.id, startMs)
        refreshPodcastStateForCurrent()
    }

    /** 倒放渲染：IO 线程整首解码翻转落盘（缓存命中直接回） */
    override suspend fun renderReversed(
        song: Song,
        onProgress: (Float) -> Unit,
    ): Song = kotlinx.coroutines.withContext(Dispatchers.IO) {
        ReverseRenderer(appContext).render(song, onProgress).song
    }

    /** 定点播放（倒放切入/退出保内容点）：同曲直接 seek，异曲走 setQueue 并寄存起始进度（首曲落地时
     * 带上）。 */
    override fun playAtPosition(song: Song, queue: List<Song>, startPositionMs: Long) {
        alive() ?: return
        _state.value.currentSong?.takeIf {
            keyOf(it) == keyOf(song) && _state.value.queue.isNotEmpty()
        }?.let {
            seekTo(startPositionMs)
            resume()
            return
        }
        nextQueueSeekMs = startPositionMs.coerceAtLeast(0L)
        play(song, queue)
    }

    /** 当前曲的书签/章节进状态：书签同步读存储，内嵌章节 IO 读文件头后合并 */
    private fun refreshPodcastStateForCurrent() {
        val song = podcastLocalSong() ?: run {
            clearPodcastStateIfShown()
            return
        }
        val entry = podcastStore.entry(song.id)
        updateState {
            it.copy(
                podcastBookmarks = entry?.bookmarks ?: emptyList(),
                podcastChapters = PodcastLogic.mergeChapters(
                    embedded = it.podcastChapters.filter { chapter -> chapter.embedded },
                    manual = entry?.chapters ?: emptyList(),
                ),
            )
        }
        scope.launch(Dispatchers.IO) { loadEmbeddedChapters(song) }
    }

    /** 非播客/非本地曲：书签章节清掉（本来就空时不发无谓状态） */
    private fun clearPodcastStateIfShown() {
        _state.value.takeIf {
            it.podcastBookmarks.isNotEmpty() ||
                it.podcastChapters.isNotEmpty()
        } ?: return
        updateState {
            it.copy(podcastBookmarks = emptyList(), podcastChapters = emptyList())
        }
    }

    /** 内嵌章节 IO 读完后与手动章节合并；切歌/关播客后旧结果作废，不串到新歌上 */
    private fun loadEmbeddedChapters(song: Song) {
        val songKey = keyOf(song)
        val embedded = podcastStore.loadEmbeddedChapters(song)
        alive() ?: return
        featureOptions.podcastMode.takeIf { it } ?: return
        _state.value.currentSong?.takeIf { keyOf(it) == songKey }
            ?: return
        val manual = podcastStore.entry(song.id)?.chapters ?: emptyList()
        updateState {
            it.copy(podcastChapters = PodcastLogic.mergeChapters(embedded, manual))
        }
    }

    /** 播客进度落盘（模式开 + 本地/已下载才记；存储层再判一次本地） */
    private fun recordPodcastProgress(song: Song?, positionMs: Long, durationMs: Long) {
        podcastLocalSong(song)?.let {
            podcastStore.recordProgress(it, positionMs, durationMs)
        }
    }

    /** 上次播客进度记录时刻（ticker 节流，5 秒落一次盘） */
    private var lastPodcastRecordMs = 0L

    // ---------------------------------------------------------------- 车载歌词 / 省流量

    override fun setCarLyricMode(mode: CarLyricMode) {
        alive() ?: return
        persistFeatureOptions { it.copy(carLyricMode = mode) }
        sessionPlayer.setMode(mode)
        updateState { it.copy(carLyricMode = mode) }
    }

    override fun setCarLyricLine(line: String?, songKey: String?) {
        alive() ?: return
        sessionPlayer.setLyricLine(line, songKey)
    }

    override fun setIslandLyric(json: String?, songKey: String?) {
        alive() ?: return
        sessionPlayer.setIslandLyric(json, songKey)
    }

    override fun setDataSaver(enabled: Boolean, quality: AudioQuality) {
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

    /** 省流量封顶开始/结束开关、档位或网络变化触发：当前曲不打断已缓冲的流继续播完，
     * 只让之后解析的歌换档——下一首若已被无缝确保成真实直链，换回懒解析地址，否则它会绕过封顶按旧档位播换的不是当前曲。 */
    private fun onDataSaverCapChanged() {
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

    // ---------------------------------------------------------------- 定时关闭

    override fun setSleepTimer(minutes: Int?, stopAfterCurrent: Boolean) {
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
    private suspend fun runSleepCountdown(deadlineMs: Long) {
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

    override fun cancelSleepTimer() {
        sleepJob?.cancel()
        sleepJob = null
        sleepTargetKey = null
        updateState { it.copy(sleepAfterCurrent = false, sleepRemainingMs = null) }
    }

    // ---------------------------------------------------------------- A-B 循环

    override fun setAbLoopA() {
        alive() ?: return
        val song = _state.value.currentSong ?: return
        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
        abLoopKey = keyOf(song)
        updateState {
            it.copy(
                abLoopA = pos,
                // 旧 B 不晚于新 A 就作废，避免设出 B<=A 的死循环区间
                abLoopB = it.abLoopB?.takeIf { b -> b > pos + AB_MIN_SPAN_MS },
            )
        }
    }

    override fun setAbLoopB() {
        alive() ?: return
        val song = _state.value.currentSong ?: return
        val a = _state.value.abLoopA ?: return
        abLoopKey.takeIf { it == keyOf(song) } ?: return
        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
        pos.takeIf { it > a + AB_MIN_SPAN_MS } ?: return
        updateState { it.copy(abLoopB = pos) }
    }

    override fun clearAbLoop() = clearAbLoopInternal()

    private fun clearAbLoopInternal() {
        abLoopKey = null
        _state.value.takeIf {
            it.abLoopA != null || it.abLoopB != null
        }?.let {
            updateState { state ->
                state.copy(abLoopA = null, abLoopB = null)
            }
        }
    }


    override fun stop() {
        userTouched = true
        // 代次递增作废所有在飞异步：stop 后慢解析不能把歌复活
        queueGen++
        qualityGen++
        recoveryJob?.cancel()
        warmUpJob?.cancel()
        setQueueJob?.cancel()
        queuePending = false
        pendingSeekMs = null
        desiredPlayWhenReady = false
        interruptionPausedWithIntent = false
        interruptionController.onStop()
        consecutiveFailures = 0
        alive()?.let {
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
        }
        cancelSleepTimer()
        clearAbLoopInternal()
        fadeInJob?.cancel()
        alive()?.let { setEnvelopeVolume(1f) }
        // 保留用户的模式/音质/增益/播放功能设置：重置成默认会静默改掉用户选择
        _state.update {
            PlaybackState(
                playMode = it.playMode,
                quality = it.quality,
                gain = it.gain,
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
                hrtfEnabled = it.hrtfEnabled,
                hrtfPendingRestore = it.hrtfPendingRestore,
            )
        }
        _positionMs.value = 0L
        _waveform.value = WaveformState.EMPTY
        spectrumProcessor.setWaveformTarget(0L, 0L, reset = true)
        spectrumProcessor.resetAnalysis()
        spectrumProcessor.resetTempoKey()
        tempoKeyFromCacheKey = null
        // 必须清盘：persist 因队列空直接 return，旧快照留着会在冷启动复活已停的队列。
        // 与保存在同一条串行队列里排队，在飞的旧保存不会后落盘复活它
        enqueuePersist(PersistOp.Clear)
        resetSpectrum()
    }

    override fun release() {
        alive() ?: return
        persist()
        isReleased = true
        queueGen++
        qualityGen++
        recoveryJob?.cancel()
        warmUpJob?.cancel()
        setQueueJob?.cancel()
        sleepJob?.cancel()
        fadeInJob?.cancel()
        interruptionController.release()
        // 先停传感器线程，再放播放器：否则传感器可能往已释放的会话下发姿态
        headTracker.stop()
        meteredNetworkMonitor.release()
        usbDacMonitor.stop()
        exoPlayer.removeListener(listener)
        exoPlayer.release()
        _state.update { it.copy(isPlaying = false, playWhenReady = false, isBuffering = false) }
        scope.cancel()
    }

    // ---------------------------------------------------------------- 地址解析

    /** 只查缓存 —— 这个方法跑在 ExoPlayer 的 Loader 线程上，
     * 绝对不允许出现网络/阻塞调用（旧实现就是在这里 runBlocking）。 */
    private fun resolveFromCache(dataSpec: DataSpec): DataSpec {
        // 已经是真实直链 → 原样放行。少了这一句，会把 https 链接的 lastPathSegment 当歌曲 id 去查缓存，
        // 永远查不到。
        dataSpec.takeIf { it.uri.scheme in PASSTHROUGH_SCHEMES }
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

    /** warmUp 目标下标：认 Exo 当前/下一首与 state 当前三处候选（判定见 [
     * AutoAdvancePolicy.warmUpTargetIndex]）。 */
    private fun warmUpTargetIndex(songKey: String): Int? {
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
    private fun aliveCurrent(gen: Long, songKey: String): Unit? =
        alive(gen)?.takeIf {
            _state.value.currentSong?.let { keyOf(it) } == songKey
        }

    /** 缓存里没有 → 异步解析 → 重新 prepare（ExoPlayer 会重新走 DataSource.open） */
    private suspend fun warmUpThenPrepare(songKey: String, gen: Long) {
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

    /** transition 还没送达、state 还停在上一首时，把 state 对齐到 Exo 已切到的下标。
     * state 已是这首时不动（曲中自愈不能把进度快照打回 0）。 */
    private fun syncStateToQueueIndex(index: Int) {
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

    /** 播放失败自愈（失败三步 + 一维计划口径）：https 拉不动先回退原始 http 地址（[
     * tryCleartextFallback]）；流级失败：清掉坏链缓存。 */
    private suspend fun recoverFromFailure(
        error: PlaybackException?,
        gen: Long,
        resolveError: String? = null,
        failureMessage: String? = null,
    ) {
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

        // 无 attempt 的链不属于原曲计划（本地文件/离线缓存/跨平台候选）：流失败若整计划重走，
        // 本地/离线会把同一条坏链原样再播一遍、无限自愈且连败计数永不增长。结构上直接收尾判定（跳歌/报错），不重走。
        val failedAttempt = failedEntry?.attempt
        val resumePlan = resolveError == null && failedAttempt != null
        failedAttempt?.takeIf { resumePlan }?.let { attempt ->
            // 流级失败续走剩余计划一次：坏链先失效，计划从出链尝试
            // 之后继续（换服务/降质都在计划里），不再逐档重走序列
            urlResolver.invalidate(songKey, qualityFor(song))
            updateState { it.copy(isBuffering = it.playWhenReady, error = null) }
            val outcome = resolveCatching(
                song,
                qualityFor(song),
                force = true,
                resumeAfter = attempt,
            )
            lastResolveError = outcome.error ?: lastResolveError
            outcome.cached?.let { cached ->
                aliveCurrent(gen, songKey) ?: return
                // 实际档位只是缓存条目属性（actualQuality 展示用），不回写决定缓存键的请求档：键恒为请求档，
                // peek/invalidate 与解析入缓存同口径。离线兜底 file: 不进直链缓存，地址直接带进重建
                rebuildCurrent(resolvedUrl = cached.url)
                return
            }
        }
        // 跨平台候选链拉流死了续试队列下一个候选：谁能出声放谁，不一死收尾
        failedEntry?.takeIf {
            resolveError == null &&
                it.actualSource != null && it.actualSource != song.source
        }?.let {
            urlResolver.invalidate(songKey, qualityFor(song))
            val next = try {
                urlResolver.resolveNextCandidate(song, qualityFor(song))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            next?.let { cached ->
                aliveCurrent(gen, songKey) ?: return
                rebuildCurrent(resolvedUrl = cached.url)
                return
            }
        }
        aliveCurrent(gen, songKey) ?: return
        // 计划走完仍播不出：跨平台同曲尾部再走一遍（解析失败时已走过
        // 的靠 claim 名额挡住不重复打），限流时不打候选网关。
        Unit.takeUnless {
            DefinitiveResolveFailure.isRateLimited(lastResolveError ?: message)
        }?.let {
            urlResolver.invalidate(songKey, qualityFor(song))
            val cross = try {
                urlResolver.resolveCrossTail(song, qualityFor(song))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            cross?.let { cached ->
                aliveCurrent(gen, songKey) ?: return
                rebuildCurrent(resolvedUrl = cached.url)
                return
            }
        }
        aliveCurrent(gen, songKey) ?: return
        // 候选序列已走完，这里只剩收尾：全失败不假播，跳歌或报错停下
        finishRecoveryFailure(song, message, lastResolveError, wasEncrypted)
    }

    /** https 直链拉不动：先回退 toHttps 前的 http 地址（不看明文开关），
     * 比降音质更对症。每首歌只试一次。true = 已回退重建，收工。 */
    private fun tryCleartextFallback(
        song: Song,
        songKey: String,
        failedEntry: com.yieyu.core.player.playback.CachedUrl?,
    ): Boolean {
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
    private fun finishRecoveryFailure(
        song: Song,
        message: String,
        lastResolveError: String?,
        wasEncrypted: Boolean,
    ) {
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
    private fun rebuildCurrent(resolvedUrl: String? = null) {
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

    private fun rebuild(
        queue: List<Song>,
        index: Int,
        positionMs: Long,
        playWhenReady: Boolean,
        currentResolvedUrl: String? = null,
    ) {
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

    /** 真实直链（http/https）判据：无缝确保/省流量换回懒解析共用，别各写一份 */
    private fun String?.isDirectStreamScheme(): Boolean = this in DIRECT_STREAM_SCHEMES

    private fun keyOf(song: Song): String = "${song.source.name}|${song.id}"

    /** 本曲解析请求档（用户档位经省流量封顶后的口径）。 */
    private fun qualityFor(song: Song): AudioQuality = requestedQuality()

    private fun requestedQuality(): AudioQuality =
        featureOptions.effectiveQuality(quality, meteredNetwork)

    private fun prefetchAhead() {
        val snapshot = _state.value
        snapshot.queue.takeIf { it.isNotEmpty() } ?: return
        // 拿到链立刻播不再请求：落地/切歌不预解析下一首打别的平台，
        // 无缝确保只在曲尾 45s 窗口（ticker）触发，息屏推进仍有直链。
        refreshPodcastStateForCurrent()
        resumePodcastIfNeeded(snapshot)
    }

    /** 播客续播：单曲循环重播不续——那是明确要从头再听一遍 */
    private fun resumePodcastIfNeeded(snapshot: PlaybackState) {
        val currentSong = podcastLocalSong(snapshot.currentSong)
            ?.takeIf { snapshot.playMode != PlayMode.SINGLE_LOOP }
            ?: return
        val resumeMs = PodcastLogic.resumePositionMs(podcastStore.entry(currentSong.id))
            ?.takeIf { exoPlayer.currentPosition < it - 1_000L }
            ?: return
        seekInternal(resumeMs, resetAnalysis = false)
        _positionMs.value = resumeMs
    }

    // ---------------------------------------------------------------- 播放功能运行时

    /** 切歌钩子：A-B/响度测量/定时/淡入都在这里收口。[reason] 是 Media3 的
     * transition reason（AUTO=自然播完推进，SEEK=手动切）。 */
    private fun onTrackTransition(song: Song, reason: Int) {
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

    /** BPM/调性切歌处置：换歌清累积，缓存命中直接供数并关累积（只留脉冲）；单曲循环同曲保留已测/缓存，
     * 不重测——缓存供数中什么都不动，非缓存供数的循环也不动（累积接着测同一首）。 */
    private fun resetTempoKeyForTransition(key: String, reason: Int) {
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
    private fun handleSleepAfterCurrentTransition(key: String, reason: Int) {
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
    private fun startTransitionFade(reason: Int) {
        val fadeMs = featureOptions.crossfadeMs
        when {
            fadeMs <= 0 -> setEnvelopeVolume(1f)
            !exoPlayer.playWhenReady -> Unit
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT ->
                startFadeIn(fadeMs)
            else -> startFadeIn(minOf(fadeMs, MANUAL_FADE_IN_CAP_MS))
        }
    }

    /** 单播放器淡入：音量包络 0->1。做不到真双播放器重叠混音（两首歌同时响），这是曲尾淡出 + 曲首淡入的串行包络，
     * 界面文案如实说明。 */
    private fun startFadeIn(durationMs: Int) {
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
                    ?.let { delay(FADE_TICK_MS) }
            }
            isActive.takeIf { it }?.let { setEnvelopeVolume(1f) }
        }
    }

    // 无缝下一首下标：队列内、Exo 已有此项、且不是当前曲（单曲循环的
    // 「下一首」就是自己，解析它纯属浪费）
    private fun gaplessNextIndex(snapshot: PlaybackState, nextIndex: Int): Int? =
        nextIndex.takeIf {
            it in snapshot.queue.indices &&
                it < exoPlayer.mediaItemCount &&
                it != exoPlayer.currentMediaItemIndex
        }

    /** 无缝确保：下一首的 MediaItem 换成真实直链。 */
    private fun ensureGaplessNext() {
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
                now - gaplessEnsuredAtMs < GAPLESS_RETRY_MS
        }?.let { return }
        gaplessEnsuredKey = key
        gaplessEnsuredAtMs = now
        val gen = queueGen
        scope.launch { swapNextToDirectStream(nextIndex, song, key, gen) }
    }

    /** 无缝直链落地：解析期间队列可能已变，下标/身份/仍是下一首都对上才换，绝不换错歌 */
    private suspend fun swapNextToDirectStream(
        nextIndex: Int,
        song: Song,
        key: String,
        gen: Long,
    ) {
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

    /** progressTicker 每 250ms 调：A-B/静音裁剪/定时曲尾/淡出/无缝/分析。优先级（冲突时）：
     * A-B 循环 > 定时「播完本曲停」> 静音尾部裁剪。 */
    private fun featureTicker(positionMs: Long, durationMs: Long) {
        val snapshot = _state.value
        val playing = exoPlayer.isPlaying
        recordPodcastProgressThrottled(snapshot, positionMs, durationMs, playing)
        val songKey = snapshot.currentSong?.let { keyOf(it) }
        tryAbLoop(snapshot, songKey, positionMs, playing)
            .takeIf { it }?.let { return }
        ensureWaveformTarget(songKey, positionMs, durationMs)
        songKey?.takeIf {
            playing && !bitPerfectActive &&
                featureOptions.silenceTrimEnabled
        }?.takeIf {
            silenceTrimTicker(positionMs, durationMs, snapshot, it)
        }?.let { return }
        val remaining = durationMs.takeIf { it > 0L }
            ?.let { it - positionMs } ?: -1L
        // 定时「播完本曲停」：曲尾 400ms 内暂停，不等它推进到下一首
        Unit.takeIf {
            playing && snapshot.sleepAfterCurrent &&
                remaining in 0..SLEEP_END_WINDOW_MS &&
                sleepTargetKey == songKey
        }?.let {
            cancelSleepTimer()
            pause()
            return
        }
        // 淡出包络（淡入 job 在跑时不抢音量）
        val fadeMs = featureOptions.crossfadeMs
        Unit.takeIf {
            fadeMs > 0 && playing && remaining >= 0L &&
                fadeInJob?.isActive != true
        }?.let {
            setEnvelopeVolume(
                PlaybackFeatureMath.fadeOutVolume(remaining, fadeMs),
            )
        }
        // 无缝：曲尾 45s 内再确保一次下一首直链（防预取时直链已过期）
        Unit.takeIf {
            featureOptions.gaplessEnabled && playing &&
                remaining in 0..GAPLESS_NEAR_END_MS
        }?.let { ensureGaplessNext() }
        analysisTicker(playing)
    }

    /** 播客进度节流落盘：播放中每 5 秒记一次，进程被杀最多丢 5 秒 */
    private fun recordPodcastProgressThrottled(
        snapshot: PlaybackState,
        positionMs: Long,
        durationMs: Long,
        playing: Boolean,
    ) {
        Unit.takeIf { playing && featureOptions.podcastMode }
            ?: return
        val now = SystemClock.elapsedRealtime()
        now.takeIf { it - lastPodcastRecordMs >= 5_000L } ?: return
        lastPodcastRecordMs = now
        recordPodcastProgress(snapshot.currentSong, positionMs, durationMs)
    }

    /** A-B 循环：自然越过 B 点才跳回（手动 seek 到 B 之后不拽回来）。true = 本 tick 收工 */
    private fun tryAbLoop(
        snapshot: PlaybackState,
        songKey: String?,
        positionMs: Long,
        playing: Boolean,
    ): Boolean {
        val abA = snapshot.abLoopA ?: return false
        val abB = snapshot.abLoopB
            ?.takeIf { playing && abLoopKey == songKey }
            ?.takeIf { positionMs in it..it + AB_TRIGGER_WINDOW_MS }
            ?: return false
        seekInternal(abA, resetAnalysis = false)
        _positionMs.value = abA
        return true
    }

    /** 波形目标补设：切歌时时长未知（0），拿到真实时长后以当前位为锚建；之前播过的部分保持未知（不假装测过），
     * 之后渐进填充。 */
    private fun ensureWaveformTarget(songKey: String?, positionMs: Long, durationMs: Long) {
        songKey ?: return
        durationMs.takeIf {
            waveformTargetDurationMs <= 0L && it > 0L
        } ?: return
        waveformTargetDurationMs = durationMs
        spectrumProcessor.setWaveformTarget(durationMs, positionMs, reset = true)
    }

    /** 首尾静音裁剪。返回 true = 本 tick 已执行跳跃/切歌，ticker 收工。首部：
     * 已知且位置还在静音里（距内容起点 >500ms）才跳，每曲一次——用户手动 seek 回开头不会被再次拽走。 */
    private fun silenceTrimTicker(
        positionMs: Long,
        durationMs: Long,
        snapshot: PlaybackState,
        songKey: String,
    ): Boolean {
        val trim = spectrumProcessor.silenceTrimMs() ?: return false
        val headEnd = trim.headEndMs
        headEnd?.takeIf {
            it > 0L && headTrimmedKey != songKey &&
                positionMs < it - HEAD_TRIM_MARGIN_MS
        }?.let { end ->
            headTrimmedKey = songKey
            seekInternal(end, resetAnalysis = false)
            _positionMs.value = end
            return true
        }
        val tailStart = trim.tailStartMs?.takeIf {
            durationMs > 0L && it < durationMs &&
                positionMs >= it && tailTrimmedKey != songKey
        } ?: return false
        tailTrimmedKey = songKey
        applyPlayMode(snapshot.playMode)
        when {
            // 定时「播完本曲停」优先于切歌：尾部静音起点就是这首的终点
            snapshot.sleepAfterCurrent && sleepTargetKey == songKey -> {
                cancelSleepTimer()
                pause()
            }
            // 单曲循环：跳回内容起点重播（首部静音也一并跳过）
            snapshot.playMode == PlayMode.SINGLE_LOOP -> {
                headTrimmedKey = songKey
                val target = headEnd?.takeIf { it > 0L } ?: 0L
                seekInternal(target, resetAnalysis = false)
                _positionMs.value = target
                // 下一圈尾部还要能再触发
                tailTrimmedKey = null
            }
            exoPlayer.hasNextMediaItem() -> {
                exoPlayer.seekToNextMediaItem()
                startPlayback()
                prefetchAhead()
            }
            // 队列到头：seek 到曲尾触发自然结束（isCompleted/淡出收尾走原路）
            else -> seekInternal(durationMs, resetAnalysis = false)
        }
        return true
    }

    /** 分析轮询（4Hz）：R128 快照驱动响度增益 + 实测值/假无损摘要进状态；
     * 波形 1Hz 且覆盖变化才发新快照。显示值量化到 0.1，状态不每 tick 变。 */
    private fun analysisTicker(playing: Boolean) {
        analysisTick++
        spectrumProcessor.loudnessSnapshot()?.let { publishLoudness(it, playing) }
        Unit.takeIf { playing && analysisTick % 2L == 0L }
            ?.let { chordTicker() }
        analysisTick.takeIf { it % WAVEFORM_TICKS_PER_UPDATE == 0L }
            ?.let {
                tempoKeyTicker()
                publishWaveformIfChanged()
            }
    }

    /** 响度增益决策 + 实测值/假无损摘要进状态（量化到 0.1，没变不发） */
    private fun publishLoudness(loudness: NativeLoudness.Snapshot, playing: Boolean) {
        applyLoudnessGain(loudness, playing)
        val measuredShown = listOf(loudness.integratedLufs, loudness.shortTermLufs)
            .firstOrNull { it.isFinite() }
            ?.quantizedShown()
        val peakShown = loudness.truePeakDbtp.takeIf { it.isFinite() }?.quantizedShown()
        val gainShown = loudnessGainDbCurrent
            .takeIf { featureOptions.loudnessEnabled }
            ?.let { kotlin.math.round(it * 10f) / 10f }
        val summary = spectrumProcessor.losslessReport().summary
        val current = _state.value
        val unchanged = current.loudnessMeasuredLufs == measuredShown &&
            current.truePeakDbtp == peakShown &&
            current.loudnessGainDb == gainShown &&
            current.losslessSummary == summary
        unchanged.takeUnless { it } ?: return
        updateState {
            it.copy(
                loudnessMeasuredLufs = measuredShown,
                truePeakDbtp = peakShown,
                loudnessGainDb = gainShown,
                losslessSummary = summary,
            )
        }
    }

    private fun applyLoudnessGain(loudness: NativeLoudness.Snapshot, playing: Boolean) {
        Unit.takeIf { featureOptions.loudnessEnabled && playing }
            ?: return
        val next = PlaybackFeatureMath.loudnessDecisionDb(
            currentDb = loudnessGainDbCurrent,
            integratedLufs = loudness.integratedLufs,
            shortTermLufs = loudness.shortTermLufs,
            truePeakDbtp = loudness.truePeakDbtp,
            targetLufs = featureOptions.loudnessTargetDb,
            elapsedSeconds = loudness.durationSeconds,
            dtSeconds = PROGRESS_INTERVAL_MS / 1000f,
        ) ?: return
        next.takeIf {
            kotlin.math.abs(it - loudnessGainDbCurrent) > 0.001f
        } ?: return
        loudnessGainDbCurrent = next
        applyGainChain()
    }

    /** 显示值量化到 0.1：状态不每 tick 变 */
    private fun Double.quantizedShown(): Float =
        (kotlin.math.round(this * 10) / 10.0).toFloat()

    /** 波形快照覆盖变化才发，免得叶子无谓重组 */
    private fun publishWaveformIfChanged() {
        val snap = spectrumProcessor.waveformSnapshot() ?: return
        snap.takeIf {
            kotlin.math.abs(it.coverage - _waveform.value.coverage) >
                0.0005f
        } ?: return
        _waveform.value = WaveformState(snap.peaks, snap.coverage)
    }

    /** 和弦轮询（2Hz）：短时色度 → 模板估计 → 平滑后进状态。与 BPM/调性不同：缓存命中关累积时短时色度仍更新，和弦照常；
     * 判不了就如实 null（未识别），摘要没变不发新状态。 */
    private fun chordTicker() {
        _state.value.currentSong ?: return
        val chroma = spectrumProcessor.chromaSnapshot()
        val estimate = chroma?.let {
            com.yieyu.core.domain.util.ChordDetection.estimate(it)
        }
        val shown = chordTracker.update(estimate)
        val current = _state.value
        Unit.takeIf {
            current.chordLabel != shown?.label ||
                current.chordSummary != shown?.summary
        }?.let {
            updateState {
                it.copy(
                    chordLabel = shown?.label,
                    chordSummary = shown?.summary,
                )
            }
        }
    }

    /** BPM/调性轮询（1Hz，与波形同节拍）：缓存供数时跳过（不重复算）；否则取内核快照进状态，
     * 够可信就落缓存（下次播直接命中）。摘要没变不发新状态，避免整页重组。 */
    private fun tempoKeyTicker() {
        val song = _state.value.currentSong ?: return
        val key = keyOf(song)
        key.takeUnless { it == tempoKeyFromCacheKey } ?: return
        val snap = spectrumProcessor.tempoKeySnapshot()
        val features = SongAudioFeatures(
            bpm = snap.bpm.takeIf { snap.hasBpm },
            bpmConfidence = snap.bpmConfidence,
            keyPc = snap.keyPc.takeIf { snap.hasKey },
            keyMinor = snap.keyMinor,
            keyConfidence = snap.keyConfidence,
            energy = snap.energy,
            analyzedSeconds = snap.analyzedSeconds,
        )
        val current = _state.value
        // 切歌竞态：轮询期间已换曲就丢弃，别把上一首特征写到新曲上
        current.currentSong?.takeIf { keyOf(it) == key } ?: return
        Unit.takeIf {
            current.tempoSummary != snap.bpmSummary ||
                current.keySummary != snap.keySummary ||
                current.audioFeatures != features
        }?.let {
            updateState {
                it.copy(
                    audioFeatures = features,
                    tempoSummary = snap.bpmSummary,
                    keySummary = snap.keySummary,
                )
            }
        }
        tempoKeyCache.put(key, features).takeIf { it }
            ?.let { scope.launch { tempoKeyCache.persist() } }
    }

    // ---------------------------------------------------------------- 持久化

    private fun persist() {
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
            PersistOp.Save(toSave, progressOnly = lastSavedQueue === snapshot.queue),
        )
    }

    /** stop 清盘与保存共用一条串行队列，后到的操作覆盖先到的 */
    private fun enqueuePersist(op: PersistOp) {
        synchronized(this) {
            pendingPersist = op
            persistRunning.takeUnless { it } ?: return
            persistRunning = true
        }
        scope.launch { drainPersistQueue() }
    }

    /** 串行消费落盘队列：取走待办与关运行标记同锁，后到的操作覆盖先到的 */
    private suspend fun drainPersistQueue() {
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

    private suspend fun applyPersistOp(op: PersistOp) {
        when (op) {
            is PersistOp.Save -> {
                op.takeIf { it.progressOnly }
                    ?.let { store.saveProgress(it.snapshot) }
                    ?: run {
                        store.save(op.snapshot)
                        lastSavedQueue = op.snapshot.queue
                    }
            }
            PersistOp.Clear -> {
                store.clear()
                lastSavedQueue = null
            }
        }
    }

    private suspend fun restore() {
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

    private fun resetSpectrum() {
        _spectrum.value = FloatArray(NativeAudioBridge.BIN_COUNT)
    }

    /** [resolvedUrl] 非空时用真实直链；否则用 `yieyu://song/{source}/{id}
     * ` 伪协议交给 ResolvingDataSource 懒解析。 */
    private fun toMediaItem(index: Int, song: Song, resolvedUrl: String? = null): MediaItem {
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
            artworkCache.peek(song.coverUrl, MAX_EMBEDDED_ARTWORK_BYTES)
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
                        ?: (MEDIA_URI_PREFIX + song.source.name + "/" + Uri.encode(song.id)),
                ),
            )
            .setMediaMetadata(metadata.build())
            .build()
    }

    /** 预取封面：只补"还没图、且不是当前正在播放"的那几首。为什么不动当前这首：换 MediaItem 会重新准备播放源，
     * 为了封面去换一版换来的是切歌瞬间的毛刺——这个项目已经为"没有毛刺"付过太多学费。 */
    private fun warmArtwork() {
        val current = exoPlayer.currentMediaItemIndex
        val count = exoPlayer.mediaItemCount
        Unit.takeIf { current >= 0 && count > 0 } ?: return
        // 队尾自动推进绕回队首：预热窗口同样绕回，否则绕回那首
        // 封面没落盘、切过去通知先空一帧（与 toMediaItem 同口径）
        (0..ARTWORK_AHEAD).map { (current + it) % count }.distinct()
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

    /** 封面字节回来后只在它还没成为当前曲时替换，避免打断正在播放的那首；下标/身份/已有图逐道核对，
     * 队列变了就丢弃。 */
    private suspend fun fetchArtworkAsync(index: Int, item: MediaItem, url: String, gen: Long) {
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

    /** 封面 URI 管道：缓存命中给原图文件的 content URI（FileProvider，并授权系统界面读，
     * 锁屏/媒体面板才能打开）；没命中先给远程原图 URL，预取落盘后再换文件 URI。 */
    private fun artworkUriFor(coverUrl: String?): Uri? {
        val url = coverUrl?.takeIf { it.isNotBlank() } ?: return null
        // 本地封面本就是 file URI；远程命中缓存给文件 URI，没命中给原图 URL
        return url.takeIf { it.startsWith("http") }
            ?.let { artworkCache.peekFile(it) }
            ?.let { artworkFileUri(it) }
            ?: Uri.parse(url)
    }

    private fun artworkFileUri(file: java.io.File): Uri? = runCatching {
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

    private fun startPlaybackService() {
        // 统一走 PlaybackServiceStarter（幂等，服务已活时直接返回）
        serviceStarter.ensureStarted()
    }

    private suspend fun progressTicker() {
        // 单调调度：按绝对时刻排下一 tick。旧实现 delay(250) 在工作之后，
        // 周期 = 250 + 工作时长，采样相位持续漂移，UI 外推锚点跟着抖。
        var nextTickAt = SystemClock.elapsedRealtime()
        val context = currentCoroutineContext()
        generateSequence { Unit.takeIf { context.isActive } }
            .forEach {
                tickProgress()
                nextTickAt += PROGRESS_INTERVAL_MS
                val waitMs = nextTickAt - SystemClock.elapsedRealtime()
                waitMs.takeIf { wait -> wait > 0L }
                    ?.let { wait -> delay(wait) }
                    ?: run {
                        // 已落后（主线程卡顿）：重新对齐，不连发补 tick
                        nextTickAt = SystemClock.elapsedRealtime()
                    }
            }
    }

    private fun tickProgress() {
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

    /** 曲尾卡死安全网判定见 [AutoAdvancePolicy.stuckAtEndAction]：
     * 不发 ENDED/transition 的停法拖到正好曲尾停 READY。 */
    private fun stuckAtEndTicker() {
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
    private fun persistProgressIfDue() {
        Unit.takeIf {
            exoPlayer.isPlaying ||
                exoPlayer.playbackState == Player.STATE_BUFFERING
        } ?: return
        val now = SystemClock.elapsedRealtime()
        now.takeIf { it - lastPersistMs >= PERSIST_INTERVAL_MS }
            ?: return
        lastPersistMs = now
        persist()
    }

    private fun updateState(block: (PlaybackState) -> PlaybackState) {
        alive() ?: return
        val before = _state.value.positionMs
        _state.update(block)
        // 事件级 positionMs 变了（seek/切歌/重播）就同步独立流，叶子立刻跟上；
        // 没变的 update 不碰流，避免拿过期快照把 tick 进度打回去
        _state.value.positionMs.takeUnless { it == before }
            ?.let { _positionMs.value = it }
    }

    private companion object {
        /** 频谱抽头开关。 */
        const val AUDIO_TAP_ENABLED = true

        /** 合成/导入 IR 的载体房间号（大厅）：只驱动卷积路径，来源单独标记 */
        const val CUSTOM_IR_CARRIER_PRESET = 3

        /** 进度 tick 只写独立流（叶子收集），可以比旧的 500ms 密一倍换平滑 */
        const val PROGRESS_INTERVAL_MS = 250L
        const val RESTART_THRESHOLD_MS = 3_000L
        const val MEDIA_URI_PREFIX = "yieyu://song/"
        /** 播放中进度落盘间隔：进程被杀最多丢这么多进度；进度-only 快写不编码队列 */
        const val PERSIST_INTERVAL_MS = 5_000L

        /** 已是真实直链的 scheme：无缝确保见了就不用再换 */
        val DIRECT_STREAM_SCHEMES = setOf("http", "https")

        /** resolveFromCache 原样放行的 scheme：直链 + 本地文件（SAF/离线缓存） */
        val PASSTHROUGH_SCHEMES = DIRECT_STREAM_SCHEMES + setOf("file", "content")

        /** 投机预解析：同一批候选重复触发的抑制窗 / 两批最小间隔 */
        const val CANDIDATE_REPEAT_MS = 30_000L
        const val CANDIDATE_MIN_INTERVAL_MS = 800L

        /** 封面预取窗口：当前曲往后 2 首（与音频预取同宽，别为一首歌拉一队请求） */
        const val ARTWORK_AHEAD = 2

        /** 嵌进 MediaItem 的封面字节上限：会话 Binder 广播安全线内（见 toMediaItem） */
        const val MAX_EMBEDDED_ARTWORK_BYTES = 256 * 1024
        const val REGISTRY_CAPACITY = 200

        /** A-B 最小区间：太短就是噪音循环 */
        const val AB_MIN_SPAN_MS = 1_000L

        /** A-B 触发窗：tick 250ms x 倍速 2 = 500ms，留 2s 余量；seek 跳过不触发 */
        const val AB_TRIGGER_WINDOW_MS = 2_000L

        const val SLEEP_END_WINDOW_MS = 400L
        const val MANUAL_FADE_IN_CAP_MS = 1_200
        const val FADE_TICK_MS = 50L
        const val GAPLESS_NEAR_END_MS = 45_000L
        const val GAPLESS_RETRY_MS = 10_000L

        /** 首部静音裁剪余量：位置距内容起点不足 500ms 就不跳了，免得跳过头/抖动 */
        const val HEAD_TRIM_MARGIN_MS = 500L

        /** 波形更新节流：4 tick = 1Hz，且覆盖变化才发 */
        const val WAVEFORM_TICKS_PER_UPDATE = 4L
    }
}
