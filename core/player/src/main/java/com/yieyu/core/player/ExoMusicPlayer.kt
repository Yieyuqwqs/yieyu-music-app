package com.yieyu.core.player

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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

/**
 * warmUp 解析成功后是否要 (重新) prepare（纯逻辑，单测守）。
 *
 * 此前只在 STATE_IDLE 时 prepare：解析期间播放器若已进
 * STATE_BUFFERING（懒解析地址已被 Loader 摸过、或上一首的
 * 缓冲态还没退），解析成功也不再 prepare，Loader 不会自己
 * 回头重开已失败/未就绪的源，界面就卡在「缓冲中」。除 STATE_ENDED（已播完，prepare 会把结束态搅乱）
 * 外一律 prepare：READY/BUFFERING 下 Media3 对已 prepared
 * 的源是无操作、对出错待重试的源则真重试，两种情况都安全。
 */
internal object WarmUpPreparePolicy {
    fun shouldPrepare(playbackState: Int): Boolean =
        playbackState != Player.STATE_ENDED
}

/**
 * 自动推进的纯逻辑（单测守）：歌播完必须自己往下走，不等用户手点。
 *
 * 根因（2026-12-12 真机「听完不自动下一首、手动点才行」）：推进此前
 * 全靠 Exo playlist 内部 advance + 下一首预先可播。下一首还是懒解析
 * 地址（无缝关/无缝解析没赶上/队列刚增删）时，Exo 预加载它会撞
 * [UrlNotReadyException]，而预加载期的 load error 不报 onPlayerError
 * （还没轮到它播）；真轮到它时错误与 transition 的送达顺序不保证，
 * warmUp 若只认 state.currentSong，自动推进瞬间 state 还停在上一首，
 * 自愈被守卫挡死，STATE_ENDED 又只标记完成不推进——就停在曲尾。
 * 手动 next 能行，是因为 seek 先把 currentSong 更新了、startPlayback
 * 又补了 prepare。所以身份判定必须认 Exo 的当前/下一首下标（推进的
 * 真相在 Exo，不在还没跟上的 state），ENDED 必须有推进安全网。
 */
internal object AutoAdvancePolicy {

    /** ENDED 时的去向：停下标记完成 / 重播当前首 / 推进到某下标 */
    sealed interface EndedAction {
        data object Stop : EndedAction
        data object ReplayCurrent : EndedAction
        data class AdvanceTo(val index: Int) : EndedAction
    }

    /**
     * Exo 的 repeat/shuffle → 界面播放模式。外部控制器（车机/手表）
     * 改了 repeat/shuffle 时靠它同步回 state，否则界面模式与 Exo
     * 分叉：手动 next 在队尾成空操作、落盘还把旧模式写回去。
     * repeat OFF 界面没有对应模式（只有三种循环），保留当前模式，
     * 由 ENDED 安全网按界面模式推进——与既有口径一致。
     */
    fun playModeOf(repeatMode: Int, shuffleEnabled: Boolean, current: PlayMode): PlayMode =
        when {
            shuffleEnabled -> PlayMode.SHUFFLE
            repeatMode == Player.REPEAT_MODE_ONE -> PlayMode.SINGLE_LOOP
            repeatMode == Player.REPEAT_MODE_ALL -> PlayMode.LIST_LOOP
            else -> current
        }

    /**
     * warmUp 的目标下标：在候选下标（Exo 当前、Exo 下一首、state 当前）
     * 里找歌曲键对上的那一份。同一首歌在队列出现两次时靠下标区分，
     * 候选之外的一律不认——用户已切走的旧解析不能回魂。
     */
    fun warmUpTargetIndex(
        songKey: String,
        candidateIndices: List<Int>,
        keyAt: (Int) -> String?,
    ): Int? = candidateIndices.distinct().firstOrNull { keyAt(it) == songKey }

    /**
     * STATE_ENDED 的去向。正常情况下 repeat 模式下 Exo 自己推进、
     * 根本不进 ENDED；进了 ENDED 说明 Exo 的 repeat 与界面模式已
     * 分叉（外部会话控制器改过 repeat、队尾无下一首等），按界面
     * 模式补推进。没播放意图 / 「播完本曲停」到点 / 队列空 → 停。
     */
    fun endedAction(
        playMode: PlayMode,
        queueSize: Int,
        currentIndex: Int,
        exoNextIndex: Int,
        wantPlay: Boolean,
        sleepStopDue: Boolean,
    ): EndedAction {
        if (!wantPlay || sleepStopDue || queueSize <= 0) return EndedAction.Stop
        if (playMode == PlayMode.SINGLE_LOOP || queueSize == 1) {
            return EndedAction.ReplayCurrent
        }
        val current = currentIndex.coerceIn(0, queueSize - 1)
        // 随机模式认 Exo 算好的下一首；拿不到（repeat 被改关时为
        // INDEX_UNSET）就顺序绕回，宁可顺序也别停在曲尾
        val target = exoNextIndex.takeIf { it in 0 until queueSize && it != current }
            ?: (current + 1) % queueSize
        return EndedAction.AdvanceTo(target)
    }

    /**
     * 曲尾卡死的去向（ticker 每 250ms 问一次，[stuckForMs] 是
     * 「想播却没在播、位置贴在曲尾」已持续的时长）。
     *
     * ENDED 安全网只兜得住发了 ENDED 的停法，真机还有不发事件的：
     * 拖进度到正好曲尾，Exo 停在 READY 贴尾不 transition、不
     * ENDED；下一首懒解析错误被预加载吞掉，停在 BUFFERING 贴尾
     * 再无事件。两种都只能靠 ticker 发现「贴尾 + 想播 + 没播」
     * 持续超过宽限，再走与 ENDED 相同的推进去向。宽限按状态分：
     * BUFFERING 可能真在加载尾段/下一首，给 2s；其余状态贴尾
     * 不播就是卡死，500ms 足够排除切歌瞬态。
     *
     * 不算卡死：用户暂停（[wantPlay] 只认 Exo 的 playWhenReady，
     * 打断暂停保留意图时它为 false）、播放被系统压制
     * （[suppressed]，如瞬时焦点丢失，推进会跟打断策略打架）、
     * 正在播、位置还没贴尾。返回 null = 不是卡死或宽限未到，
     * 调用方据此清零/保留计时。
     */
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

    /**
     * 头部追踪运行时状态：默认关（传感器不注册、零耗电），重启不自动恢复
     * （同 HRTF 取舍，只留 pendingRestore 提示）。偏航平滑只在传感器
     * 回调线程推进，[headYawSmoother] 的当前值经 @Volatile 镜像读出。
     */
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

    /** 每首歌当前实际使用的音质（失败降档后只影响这一首，不改用户的全局选择） */
    private val effectiveQuality = ConcurrentHashMap<String, AudioQuality>()

    private val resolver = ResolvingDataSource.Resolver { dataSpec -> resolveFromCache(dataSpec) }

    // 拉流恢复旧版口径：DefaultHttpDataSource（不传 OkHttp client），
    // 跨协议重定向跟随、20/25 秒超时，见 LegacyStreamingPolicy。
    // 秒播批换 OkHttpDataSource + 关跨协议重定向后真机放不了歌，
    // 连接池复用的收益不值得拿能播换。直链 http/https 都直接播
    // （旧版口径）；明文开关只管网关接口请求，不堵拉流。
    private val httpFactory = HeaderAwareDataSources.create(
        context = appContext,
        headersFor = { uri -> urlResolver.headersFor(uri.toString()) },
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
        if (!tempoKeyCache.loaded) tempoKeyCache.load()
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
        if (headTrackingOn) onHeadYaw(sensorYawDegrees)
    }

    /** 传感器偏航（传感器线程）：平滑防抖 + 节流下发声场链 */
    private fun onHeadYaw(sensorYawDegrees: Float) {
        val now = SystemClock.elapsedRealtimeNanos()
        val dtMs = if (lastHeadPoseNanos == 0L) {
            20f
        } else {
            (now - lastHeadPoseNanos) / 1_000_000f
        }
        lastHeadPoseNanos = now
        // 低通平滑防抖；传感器采样已节流 50Hz，这里再节流声场下发到 50Hz 上限
        smoothedHeadYawRad = headYawSmoother.update(
            HeadTrackingLogic.headYawRadFromSensorYawDegrees(sensorYawDegrees),
            dtMs,
        )
        val degrees = Math.toDegrees(smoothedHeadYawRad.toDouble()).toFloat()
        if (kotlin.math.abs(degrees - _headYawDegrees.value) >= 0.5f) {
            _headYawDegrees.value = degrees
        }
        if (now - lastSpatialApplyNanos >= 20_000_000L) {
            lastSpatialApplyNanos = now
            applySpatialChain()
        }
    }

    /** 最近一次换房间到底有没有装到 IR（界面显示"真实 IR / 算法内核"用） */
    @Volatile
    private var irLoaded = false

    /** 上一次真正装载过 IR 的房间号：用来避免每次拖推子都重装 */
    /**
     * 当前装载的 IR 身份键："builtin:<preset>" / "synth:<id>" /
     * "imported:<id>" / "off"。换 IR 才重装，拖推子不重建分区。
     */
    private var lastIrKey: String = "none"


    /**
     * 音频抽头（第三版）：音频线程只把 PCM 交给 C 侧环形缓冲，
     * FFT 由下面的频谱拉取循环在 UI 线程做 —— 音频回调里没有 JNI 重活。
     *
     * 抽头不可用时处理器自己回退到"Kotlin 字节直传"，所以它不可能吃掉声音。
     */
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

    /**
     * 处理器链：抽头效果链 → 升频 → 静音跳过 → Sonic → 声码器。
     * 倍速/变调路由与进度换算都归链管（见 YieyuAudioProcessorChain），
     * 高质量关时与 Media3 默认链逐项一致。
     */
    private val processorChain = YieyuAudioProcessorChain(
        customProcessors = buildList<AudioProcessor> {
            if (AUDIO_TAP_ENABLED) add(spectrumProcessor)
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
        // 焦点与耳机拔出都由 AudioInterruptionController 自管：
        // Exo 自带处理只有「抢/不抢」两档，做不了导航压低音量，
        // 耳机拔出也没有独立开关。两处都关掉，避免双重处理打架。
        .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ false)
        .setHandleAudioBecomingNoisy(false)
        // 缓冲恢复旧版：不设 LoadControl，吃 Media3 默认值
        // （min/max 50s、首播 2.5s）。秒播批的 800ms 首播与
        // 拉流栈更换同批上线、真机放不了歌，先整体回旧口径
        // 排除变量；instantLoadControl 保留未删，验证能播后
        // 可单独再开。
        .build()

    /**
     * 给 MediaSession 的播放器：包了一层车载歌词 metadata 写入
     * （[CarLyricMetadataPlayer]），其余行为与 ExoPlayer 完全一致。
     * 类型放宽为 [Player] 后 PlaybackService 的 Builder(this, player)
     * 接口不变，服务类型/浏览树那一路不用跟这里耦合。
     */
    private val sessionPlayer = CarLyricMetadataPlayer(exoPlayer)

    /** 只给 MediaSessionService 用，UI 层永远拿不到 ExoPlayer */
    internal val player: Player get() = sessionPlayer

    /**
     * 三条独立增益线相乘下发 exoPlayer.volume：
     * 淡入淡出包络 [envelopeVolume]、焦点压低 [duckFactor] 与
     * 音乐闹钟渐强 [alarmFadeFactor]。共用一条线时导航压低会被
     * 淡入的下一步覆盖、压低结束又会把淡入中的音量顶满——
     * 分开相乘后谁都不踩谁。闹钟线不落盘，进程重启自动回 1。
     */
    private var envelopeVolume = 1f
    private var duckFactor = 1f
    private var alarmFadeFactor = 1f

    private fun applyVolume() {
        // 直通时软件音量必须钉在 1.0：淡化/压低/闹钟渐强都是样本缩放，
        // 会毁 bit-perfect 与 DoP 标记。音量交给系统媒体音量/DAC 硬件音量。
        exoPlayer.volume = if (bitPerfectActive) {
            1f
        } else {
            (envelopeVolume * duckFactor * alarmFadeFactor).coerceIn(0f, 1f)
        }
    }

    override fun setAlarmFadeFactor(factor: Float) {
        if (isReleased) return
        alarmFadeFactor = if (factor.isFinite()) factor.coerceIn(0f, 1f) else 1f
        applyVolume()
    }

    private fun setEnvelopeVolume(value: Float) {
        envelopeVolume = value.coerceIn(0f, 1f)
        applyVolume()
    }

    /** 临时打断暂停中但保留播放意图（界面显示播放中，点暂停可取消自动续播） */
    private var interruptionPausedWithIntent = false

    /**
     * 声音打断控制器：来电暂停+自动续播、导航压低（DUCK 档）、
     * 别的播放器抢走暂停不续播、耳机拔出暂停。策略纯逻辑见
     * AudioInterruptionPolicy，这里只把 Decision 落到播放器上。
     */
    private val interruptionController = AudioInterruptionController(
        context = appContext,
        initialBehavior = featureOptions.audioFocus,
        initialPauseOnNoisy = featureOptions.pauseOnNoisy,
        callbacks = object : AudioInterruptionController.Callbacks {
            override fun intendsPlay(): Boolean =
                _state.value.playWhenReady || desiredPlayWhenReady

            override fun pauseForInterruption(clearPlayIntent: Boolean) {
                fadeInJob?.cancel()
                setEnvelopeVolume(1f)
                interruptionPausedWithIntent = !clearPlayIntent
                if (clearPlayIntent) desiredPlayWhenReady = false
                exoPlayer.pause()
                updateState {
                    if (clearPlayIntent) {
                        it.copy(playWhenReady = false, isPlaying = false, isBuffering = false)
                    } else {
                        // 保留意图：界面仍显示播放中，用户点暂停可取消自动续播
                        it.copy(isPlaying = false)
                    }
                }
                persist()
                resetSpectrum()
            }

            override fun resumeAfterInterruption() {
                interruptionPausedWithIntent = false
                if (isReleased || exoPlayer.mediaItemCount == 0) return
                desiredPlayWhenReady = true
                if (exoPlayer.playbackState == Player.STATE_IDLE) exoPlayer.prepare()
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

    /**
     * 队列代次：setQueue/stop/release/用户先行操作时递增。
     * 所有异步路径（首曲解析、restore、切音质、recover、warmUp）捕获代次，
     * await 后不一致就放弃——否则慢解析会覆盖新队列、暂停后回魂、restore 劫持用户操作。
     */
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

    /** 自己下发 repeat/shuffle 中：回调不是外部改动，别同步回 state 打架 */
    private var applyingPlayMode = false

    /** 解析窗口内的 seek 目标，落队列时一并应用 */
    private var pendingSeekMs: Long? = null

    /**
     * 下一次 setQueue 的起始进度（手动换源保进度用）：setQueue 会清
     * pendingSeekMs，且首曲缓存命中时解析可能同步落地，事后补写来不及，
     * 所以先寄存、setQueue 消费。
     */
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

    /**
     * 落盘操作合并：高频调用只保留最新一份，串行执行不乱序。
     * 清盘（stop）也走同一条队列——以前清盘是独立协程，与在飞的
     * 保存竞态时旧快照可能后落盘，把已停掉的队列在冷启动复活。
     */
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

    /**
     * 已试过跨平台兜底的歌：原平台穷尽后只兜底一次，防网关限流放大。
     * 换队列清空、手动重试解除、播通（READY）后解除。
     */
    private val crossFallbackTried = mutableSetOf<String>()

    /** 用户选的音质档位；省流量封顶只影响解析时用的档位，不改这个值 */
    @Volatile
    private var quality: AudioQuality = AudioQuality.HIGH

    @Volatile
    private var meteredNetwork: Boolean = meteredNetworkMonitor.metered.value

    // ---- 播放类功能运行时状态 ----
    /**
     * 用户主增益（state.gain）；响度增益叠在它上面一起下发 C 层。
     * 初值来自音效偏好；偏好里没存过（老版本升级）时先 1.0，
     * restore() 拿到旧播放快照后迁移过来（见 restore）。
     */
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
            if (mediaItem == null) return
            // 换了歌：假无损的统计必须清零，否则会把上一首的频谱算到这一首头上
            val songs = _state.value.queue
            // 按 Exo 的当前下标定位，不按 song id 反查：队列里同一首歌出现两次时
            // indexOfFirst 永远拉回第一份，hasNext/预取/持久化全错位。
            val index = exoPlayer.currentMediaItemIndex
            if (index !in songs.indices) return
            // 切歌前把上一首播客进度落盘（自然播完时位置在曲尾，记为已听完）
            val previousSong = _state.value.currentSong
            if (previousSong != null && keyOf(previousSong) != keyOf(songs[index])) {
                recordPodcastProgress(
                    previousSong, _positionMs.value, _state.value.durationMs,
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
            // 自动推进到一首懒解析还没就绪的歌：预加载期的 UrlNotReady
            // 不报 onPlayerError、或错误先于 transition 送达时，warmUp
            // 可能已被旧守卫挡掉/根本没被叫起。transition 落地后若
            // 播放器已因这首的地址未就绪停下（IDLE/BUFFERING 都算，
            // 只认 IDLE 会漏掉错误先到、状态还停在 BUFFERING 的顺序），
            // 这里补叫一次自愈，
            // 不等用户手点下一首。
            val notReadyKey = notReadyKeyOf(exoPlayer.playerError)
            if (exoPlayer.playbackState != Player.STATE_READY &&
                notReadyKey == keyOf(songs[index]) &&
                (warmUpJob?.isActive != true || warmUpKey != notReadyKey)
            ) {
                // 在飞 warmUp 解析的是别的歌（上一首的残留）时换人：
                // 它落地时目标已不在候选里会直接返回，不换人就没人
                // 给这首自愈。解析本身 single-flight，不重复打网关。
                warmUpJob?.cancel()
                val gen = queueGen
                warmUpJob = scope.launch { warmUpThenPrepare(notReadyKey, gen) }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // 控制器自己下发决策引发的回调不是用户意图，别再喂回焦点策略
            if (!interruptionController.isApplyingDecision) {
                applyPlayIntent(playWhenReady)
            }
            // state.playWhenReady 是「意图」不是 exo 的瞬时值：临时打断暂停时
            // exo 已停但意图保留。取 exo 当前值而非回调参数——请求焦点被拒时
            // 控制器已在回调里同步暂停，参数还是旧的 true
            val intent = exoPlayer.playWhenReady || interruptionPausedWithIntent
            updateState {
                it.copy(
                    playWhenReady = intent,
                    // 暂停意图下不该常驻转圈；缓冲指示只在想播时有意义
                    isBuffering = it.isBuffering && intent,
                )
            }
            // 外部遥控（耳机键/车机）暂停也落盘，不只 UI 暂停
            if (!playWhenReady) persist()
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
                    _state.value.currentSong?.let { crossFallbackTried.remove(keyOf(it)) }
                    updateState {
                        val duration = exoPlayer.duration.takeIf { d -> d > 0L } ?: it.durationMs
                        it.copy(isBuffering = false, durationMs = duration)
                    }
                }
                Player.STATE_ENDED -> {
                    // 淡出包络不能残留到下一轮播放
                    fadeInJob?.cancel()
                    setEnvelopeVolume(1f)
                    // 推进安全网：repeat 正常时 Exo 自己推进、不会进
                    // ENDED；进了这里还想播就按界面模式补推进/重播，
                    // 不能只标记完成停在曲尾等用户手点（见
                    // AutoAdvancePolicy）。真停下才标记完成。
                    if (!handlePlaybackEnded()) {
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
            if (!isPlaying) resetSpectrum()
        }

        // 外部控制器（车机/手表/系统面板）改 repeat/shuffle：同步回
        // state 并按界面模式归一 Exo（shuffle+repeat-one 这类界面
        // 表达不了的组合不能留着，否则 UI 显示随机、实际单曲循环）。
        // 自己 applyPlayMode 触发的回调模式已一致，守卫挡住回环。
        override fun onRepeatModeChanged(repeatMode: Int) = syncPlayModeFromExo()

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) =
            syncPlayModeFromExo()

        private fun syncPlayModeFromExo() {
            if (applyingPlayMode) return
            val current = _state.value.playMode
            val synced = AutoAdvancePolicy.playModeOf(
                exoPlayer.repeatMode,
                exoPlayer.shuffleModeEnabled,
                current,
            )
            // 模式没变也要归一：repeat OFF / shuffle+repeat-one
            // 这类组合映射回当前模式，但 Exo 内部仍是分叉状态
            applyPlayMode(synced)
            if (synced == current) return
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

    /**
     * STATE_ENDED 推进安全网（判定见 [AutoAdvancePolicy.endedAction]）。
     * 返回 true = 已补推进/重播，调用方不要再标记完成。
     * 只动队列推进：seek + 意图下发，不碰解析/拉流。
     */
    private fun handlePlaybackEnded(): Boolean {
        if (isReleased || queuePending) return false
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
                if (sleepStopDue) cancelSleepTimer()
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

    /**
     * 任何入口（UI/通知/耳机键/车机）的播放意图都从这里进焦点策略：
     * 想播就请求焦点（被拒/延迟时控制器会同步暂停回来），
     * 想停就放弃焦点并取消自动续播约定。
     */
    private fun applyPlayIntent(playWhenReady: Boolean) {
        desiredPlayWhenReady = playWhenReady
        if (playWhenReady) {
            interruptionController.onUserPlay()
        } else {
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
        meteredNetworkMonitor.metered.collect { metered ->
            if (metered == meteredNetwork) return@collect
            val wasEffective = featureOptions.effectiveQuality(quality, meteredNetwork)
            meteredNetwork = metered
            updateState { it.copy(meteredNetwork = metered) }
            if (featureOptions.effectiveQuality(quality, metered) != wasEffective) {
                onDataSaverCapChanged()
            }
        }
    }

    /** 频谱 + 节拍脉冲拉取（20fps）：暂停时不空转 FFT，脉冲归零画面静止 */
    private suspend fun spectrumTicker() {
        val bins = FloatArray(NativeAudioBridge.BIN_COUNT)
        while (true) {
            if (!_state.value.isPlaying) {
                if (_beatPulse.value != 0f) _beatPulse.value = 0f
                delay(500)
                continue
            }
            if (spectrumProcessor.analyze(bins) > 0) _spectrum.value = bins.copyOf()
            // 节拍脉冲同节拍取（轻量通路，不跑自相关）；变化太小不发，
            // 免得叶子节点无谓重组
            val pulse = spectrumProcessor.beatPulse()
            if (kotlin.math.abs(pulse - _beatPulse.value) > 0.01f) {
                _beatPulse.value = pulse
            }
            delay(50)
        }
    }

    /**
     * 把持久层的打断设置同步给控制器（init 与每次 setQueue 时调用：
     * 设置页/备份导入可能直写偏好，起播前对齐一次最稳）。
     * 正在播时切到共同播放会放弃焦点，切回抢焦点会立刻请求。
     */
    private fun applyAudioFocusBehavior() {
        if (isReleased) return
        val options = playbackSettings.options()
        interruptionController.onSettingsChanged(options.audioFocus, options.pauseOnNoisy)
    }

    /** 声音打断策略：持久化 + 立即生效，不用等下一次起播 */
    override fun setAudioFocusBehavior(behavior: AudioFocusBehavior, pauseOnNoisy: Boolean) {
        if (isReleased) return
        persistFeatureOptions { it.copy(audioFocus = behavior, pauseOnNoisy = pauseOnNoisy) }
        interruptionController.onSettingsChanged(behavior, pauseOnNoisy)
    }

    // ---------------------------------------------------------------- 队列

    /**
     * 播放链路防御日志（tag yieyu-playback，与解析通道日志同 tag）：
     * 只记平台/音质/队列规模/状态码/耗时，不记歌名/id/直链/请求头，
     * 错误文案过 [LogRedactor]。「放不了歌」时 logcat 按 tag 过滤
     * 就能逐段看：点歌→解析→prepare→READY/ERROR 卡在哪一环。
     * runCatching 包裹：日志绝不能成为播放失败的新原因。
     */
    private fun logPlayback(message: String) {
        runCatching { Log.i(LogRedactor.PLAYBACK_LOG_TAG, message) }
    }

    private fun logPlaybackWarn(message: String) {
        runCatching { Log.w(LogRedactor.PLAYBACK_LOG_TAG, LogRedactor.redact(message)) }
    }

    override fun setQueue(songs: List<Song>, startIndex: Int) {
        if (isReleased) return
        if (songs.isEmpty()) {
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
        // 降档记录只属于上一条队列，换队列重播不该还是降档版
        effectiveQuality.clear()
        fallbackTried.clear()
        crossFallbackTried.clear()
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
        if (pendingSeekMs == null && featureOptions.podcastMode) {
            val startSong = songs[startIndex.coerceIn(0, songs.lastIndex)]
            if (startSong.isLocalFile()) {
                pendingSeekMs = PodcastLogic.resumePositionMs(
                    podcastStore.entry(startSong.id),
                )
            }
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

        // 秒播快路径：本地文件 / 直链已在缓存（刚播过）时同步落地
        // prepare，不进解析协程——点击这一帧
        // 就开始读文件/拉流。上面的状态更新已乐观完成（currentSong 已切、
        // isBuffering=true、playWhenReady=true），UI 不等解析先反馈。
        val immediate = immediateFirstUrl(songs[index])
        if (immediate != null) {
            queuePending = false
            landQueue(songs, index, gen, first = immediate, firstError = null)
            return
        }

        // 先把首曲地址拿到再 prepare：避免「先报一次 UrlNotReady 再自愈」的抖动
        setQueueJob = scope.launch {
            var first: CachedUrlRef? = null
            var firstError: String? = null
            // 解析期间用户切了音质：按新音质重解析首曲，别拿旧音质开播却显示新音质
            while (true) {
                val q = qualityFor(songs[index])
                val outcome = resolveCatching(songs[index], q)
                if (gen != queueGen || isReleased) return@launch
                if (qualityFor(songs[index]) == q) {
                    first = outcome.cached?.let { CachedUrlRef(it.url) }
                    firstError = outcome.error
                    break
                }
            }
            queuePending = false
            landQueue(songs, index, gen, first = first, firstError = firstError)
        }
    }

    /**
     * 首曲零等待地址：本地文件直通（SAF Uri 即直链，不联网不解析）；
     * 网络曲只查 UrlResolver 直链缓存（peek 不返回智能离线文件
     * 顶替，离线只作联网解析失败兜底）。命中顺带把实际音质/来源写进
     * 状态（与 resolveCatching 命中时同一口径）。未命中返回 null，
     * 走正常异步解析——绝不在这里联网。
     */
    private fun immediateFirstUrl(song: Song): CachedUrlRef? {
        if (song.isLocalFile()) {
            val uri = song.localUriString() ?: return null
            // 与旧解析路径同口径：本地文件实际音质即所选档位，如实标注
            updateState {
                it.copy(actualQuality = qualityFor(song), actualSource = song.source)
            }
            return CachedUrlRef(uri)
        }
        val hit = urlResolver.peek(UrlResolver.keyOf(keyOf(song), qualityFor(song)))
            ?: return null
        updateState {
            it.copy(
                actualQuality = hit.actualQuality,
                actualSource = hit.actualSource,
                sourceSwitchNote = hit.sourceSwitchNote,
            )
        }
        return CachedUrlRef(hit.url)
    }

    /**
     * 队列落地：首曲地址已定（快路径同步 / 解析协程回来）后统一走这里。
     * 首曲直接用**真实直链**（MediaItem.fromUri(url)），ExoPlayer 从 URL
     * 就能判断容器类型，不依赖自定义协议 + 懒解析；其余曲目仍用
     * yieyu:// 懒解析（本地曲在 toMediaItem 里直通），切歌时查缓存。
     */
    private fun landQueue(
        songs: List<Song>,
        index: Int,
        gen: Long,
        first: CachedUrlRef?,
        firstError: String?,
    ) {
        exoPlayer.setMediaItems(
            songs.mapIndexed { i, song ->
                toMediaItem(i, song, resolvedUrl = if (i == index) first?.url else null)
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
        if (first == null) {
            // 首曲解析已失败：绝不 prepare 懒解析地址再触发
            // warmUp→recover 把解析整链重跑——解析失败直接收尾
            // （自动跳下一首或显示通道明细+重试），不重跑。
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
        // 焦点显式请求，不只靠 onPlayWhenReadyChanged 边沿：上一首
        // playWhenReady 本就是 true 时赋值不触发回调，焦点若已被
        // 放弃（设置切换/打断收尾）就没人重新请求。onUserPlay
        // 幂等（已持有不重复请求），回调已请求过时这里是空操作。
        if (desiredPlayWhenReady) interruptionController.onUserPlay()
        if (desiredPlayWhenReady) serviceStarter.ensureStarted(foreground = true)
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

    /**
     * resolve 的包装：CancellationException 必须放行，不能吞掉结构化并发。
     * 不套解析总超时、不自动跨平台换源（UrlResolver 旧版默认口径）。
     * Error 也收成失败结果：解析层抛 LinkageError 之类不能炸掉
     * 播放协程、更不能跳过自愈收尾（OOM 类除外，原样上抛）。
     */
    private suspend fun resolveCatching(
        song: Song,
        quality: AudioQuality,
        force: Boolean = false,
    ): ResolveOutcome = try {
        val resolved = urlResolver.resolve(song, quality, force = force)
        ResolveOutcome(resolved.also { cached ->
            if (_state.value.currentSong?.let { keyOf(it) } == keyOf(song)) {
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
        // 失败原因既进日志（脱敏）也原样带回调用方进 UI：
        // 通道链已汇总各通道原因/超时，真机上必须看得见、能重试，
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
        val current = _state.value.currentSong
        if (current != null && keyOf(current) == keyOf(song) && _state.value.queue.isNotEmpty()) {
            toggle()
            return
        }
        val songs = queue.ifEmpty { listOf(song) }
        // 同一首歌在队列里出现两次时，优先认调用方指的那一份（同一对象），
        // 认不出再按 source+id 找第一份。
        val byIdentity = songs.indexOfFirst { it === song }
        val index = if (byIdentity >= 0) {
            byIdentity
        } else {
            songs.indexOfFirst { it.id == song.id && it.source == song.source }.coerceAtLeast(0)
        }
        setQueue(songs, index)
    }

    // ---------------------------------------------------------------- 队列增删移清

    /**
     * 队列结构变更的统一落点。
     *
     * - 解析窗口内（queuePending）：Exo 里还是旧队列、setQueue 协程攥着旧列表，
     *   直接改 Exo/状态都会被落地时覆盖——只能按新队列重建 setQueue，
     *   并保留窗口内的播放意图（用户已暂停就不能被重建复活）。
     * - 正常态：调用方先改 state（transition 监听按 state.queue 定位），
     *   再对 Exo 做增量操作（add/remove/move），当前曲播放不中断。
     */
    private fun rebuildQueuePreservingIntent(newQueue: List<Song>, newIndex: Int) {
        val wantPlay = desiredPlayWhenReady
        setQueue(newQueue, newIndex)
        if (!wantPlay) pause()
    }

    override fun playNext(song: Song) {
        if (isReleased) return
        val snapshot = _state.value
        if (snapshot.queue.isEmpty() || snapshot.currentSong == null) {
            play(song)
            return
        }
        val insertAt = (snapshot.index + 1).coerceIn(0, snapshot.queue.size)
        val newQueue = snapshot.queue.toMutableList().apply { add(insertAt, song) }
        songRegistry[keyOf(song)] = song
        if (queuePending) {
            rebuildQueuePreservingIntent(newQueue, snapshot.index.coerceAtLeast(0))
            return
        }
        updateState { it.copy(queue = newQueue) }
        if (exoPlayer.mediaItemCount > 0) {
            exoPlayer.addMediaItem(insertAt, toMediaItem(insertAt, song))
        }
        // 不预解析下一首：投机请求是网关限流的来源之一（见 PrefetchPolicy）
        persist()
    }

    override fun enqueue(song: Song) {
        if (isReleased) return
        val snapshot = _state.value
        if (snapshot.queue.isEmpty() || snapshot.currentSong == null) {
            // 无当前曲时加入队列即开始播（主流行为），不是只躺在队列里
            play(song)
            return
        }
        val newQueue = snapshot.queue + song
        songRegistry[keyOf(song)] = song
        if (queuePending) {
            rebuildQueuePreservingIntent(newQueue, snapshot.index.coerceAtLeast(0))
            return
        }
        updateState { it.copy(queue = newQueue) }
        if (exoPlayer.mediaItemCount > 0) {
            exoPlayer.addMediaItem(newQueue.lastIndex, toMediaItem(newQueue.lastIndex, song))
        }
        persist()
    }

    /**
     * 列表可见投机预解析（搜索结果等）：只前 1~2 首、计费/省流量
     * 口径见 [PrefetchPolicy]。同一批候选 30 秒内不重复投机
     * （页面重组/返回会反复触发），两次投机至少间隔 800ms
     * 防连搜刷解析通道；已在直链缓存的跳过——
     * 点击时 immediateFirstUrl 直接命中，不必再打解析。
     * 预解析与真点击同 key single-flight：点下去正好接上在飞的
     * 那次解析，不重复打网络。失败静默（UrlResolver.prefetch 口径）。
     */
    override fun prefetchCandidates(songs: List<Song>) {
        if (isReleased || songs.isEmpty()) return
        val selected = PrefetchPolicy.selectCandidates(
            songs,
            meteredNetwork = meteredNetwork,
            dataSaverEnabled = featureOptions.dataSaverEnabled,
        )
        if (selected.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        val keys = selected.map { keyOf(it) }
        if (keys == lastCandidateKeys &&
            now - lastCandidatePrefetchMs < CANDIDATE_REPEAT_MS
        ) {
            return
        }
        if (now - lastCandidatePrefetchMs < CANDIDATE_MIN_INTERVAL_MS) return
        lastCandidateKeys = keys
        lastCandidatePrefetchMs = now
        for (song in selected) {
            songRegistry[keyOf(song)] = song
            if (urlResolver.peek(
                    UrlResolver.keyOf(keyOf(song), qualityFor(song)),
                ) != null
            ) {
                continue
            }
            urlResolver.prefetch(scope, listOf(song), qualityFor(song))
        }
    }

    override fun removeFromQueue(index: Int) {
        if (isReleased) return
        val snapshot = _state.value
        if (index !in snapshot.queue.indices) return
        if (snapshot.queue.size == 1) {
            stop()
            return
        }
        val newQueue = snapshot.queue.toMutableList().apply { removeAt(index) }
        if (index != snapshot.index) {
            removeNonCurrentFromQueue(snapshot, index, newQueue)
        } else {
            removeCurrentFromQueue(snapshot, index, newQueue)
        }
    }

    /** 删的不是当前曲：增量删除，播放不中断，只修正下标 */
    private fun removeNonCurrentFromQueue(
        snapshot: PlaybackState,
        index: Int,
        newQueue: List<Song>,
    ) {
        val newIndex = if (index < snapshot.index) snapshot.index - 1 else snapshot.index
        if (queuePending) {
            rebuildQueuePreservingIntent(newQueue, newIndex.coerceAtLeast(0))
            return
        }
        updateState { it.copy(queue = newQueue, index = newIndex) }
        if (exoPlayer.mediaItemCount > index) {
            exoPlayer.removeMediaItem(index)
        }
        persist()
    }

    /**
     * 删的是当前曲：播下一首；删的是队尾则按模式绕回队首，
     * 单曲循环没有「下一首」概念，退到上一首。暂停意图保留（删歌不擅自开播）。
     */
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
        if (queuePending) {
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
        if (isReleased || from == to) return
        val snapshot = _state.value
        if (from !in snapshot.queue.indices || to !in snapshot.queue.indices) return
        val newQueue = snapshot.queue.toMutableList().apply { add(to, removeAt(from)) }
        val newIndex = when {
            from == snapshot.index -> to
            from < snapshot.index && to >= snapshot.index -> snapshot.index - 1
            from > snapshot.index && to <= snapshot.index -> snapshot.index + 1
            else -> snapshot.index
        }
        if (queuePending) {
            rebuildQueuePreservingIntent(newQueue, newIndex.coerceAtLeast(0))
            return
        }
        updateState { it.copy(queue = newQueue, index = newIndex) }
        if (exoPlayer.mediaItemCount > maxOf(from, to)) {
            exoPlayer.moveMediaItem(from, to)
        }
        persist()
    }

    override fun clearQueue() {
        if (isReleased) return
        val snapshot = _state.value
        val current = snapshot.currentSong ?: return
        if (snapshot.queue.size <= 1) return
        if (queuePending) {
            rebuildQueuePreservingIntent(listOf(current), 0)
            return
        }
        updateState { it.copy(queue = listOf(current), index = 0) }
        trimExoQueueToCurrent()
        persist()
    }

    /** 先删当前曲之后的、再删之前的：当前项本身不动，播放不中断 */
    private fun trimExoQueueToCurrent() {
        if (exoPlayer.mediaItemCount <= 0) return
        val currentIndex = exoPlayer.currentMediaItemIndex
        if (currentIndex + 1 < exoPlayer.mediaItemCount) {
            exoPlayer.removeMediaItems(currentIndex + 1, exoPlayer.mediaItemCount)
        }
        if (currentIndex > 0) {
            exoPlayer.removeMediaItems(0, currentIndex)
        }
    }

    override fun retryCurrent() {
        if (isReleased) return
        val song = _state.value.currentSong ?: return
        if (queuePending) {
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
        crossFallbackTried.remove(songKey)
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
        if (isReleased || gen != queueGen || queuePending) return
        if (_state.value.currentSong?.let { keyOf(it) } != songKey) return
        if (outcome.cached == null) {
            // 手动重试原平台仍失败：同样跨平台兜底一次再报错
            if (tryCrossSourceFallback(song, songKey, gen)) return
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
        val index = exoPlayer.currentMediaItemIndex
            .takeIf { it in snapshot.queue.indices } ?: snapshot.index
        if (index !in snapshot.queue.indices) return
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

    /**
     * 手动换源：当前曲换成其他平台版本，队列其余曲目与下标不变，
     * 从原进度继续播。走 setQueue 全量重建（解析窗口/代次守卫现成），
     * 进度靠 pendingSeekMs 在首曲落地时带上。
     */
    override fun replaceCurrent(song: Song) {
        if (isReleased) return
        val snapshot = _state.value
        val index = snapshot.index
        if (snapshot.currentSong == null || index !in snapshot.queue.indices) {
            play(song)
            return
        }
        if (keyOf(snapshot.currentSong) == keyOf(song)) return
        val position = exoPlayer.currentPosition.coerceAtLeast(0L)
        val newQueue = snapshot.queue.toMutableList().apply { this[index] = song }
        // 原进度寄存给 setQueue 消费，首曲落地时带上（时长对不齐时 Exo 钳制）
        nextQueueSeekMs = position
        setQueue(newQueue, index)
    }

    override fun pause() {
        if (isReleased) return
        userTouched = true
        desiredPlayWhenReady = false
        if (!exoPlayer.playWhenReady) {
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
        if (isReleased) return
        userTouched = true
        desiredPlayWhenReady = true

        if (queuePending) {
            updateState { it.copy(playWhenReady = true, isBuffering = true, error = null) }
            serviceStarter.ensureStarted(foreground = true)
            return
        }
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
        serviceStarter.ensureStarted(foreground = true)
        updateState { it.copy(error = null, isCompleted = false, playWhenReady = true) }
    }

    override fun toggle() {
        // 缓冲中 isPlaying=false 但意图是播：按 playWhenReady 判，否则停不下来
        if (_state.value.playWhenReady) pause() else resume()
    }

    /**
     * 开始播的唯一入口：先保证播放服务活着，再推播放状态。
     *
     * 顺序不能反：服务不活时通知栏会是空的（MediaSession 只存在于服务里）。
     */
    private fun startPlayback() {
        desiredPlayWhenReady = true
        serviceStarter.ensureStarted(foreground = true)
        // 错误后播放器停在 STATE_IDLE：seek 到下一首只改位置不加载，
        // 只设 playWhenReady 永远不出声、界面干转圈。IDLE 必须先
        // prepare（与 resume/打断恢复同口径），其余状态 prepare 无益。
        if (exoPlayer.playbackState == Player.STATE_IDLE) exoPlayer.prepare()
        exoPlayer.playWhenReady = true
        updateState { it.copy(playWhenReady = true) }
    }

    /**
     * 手动切歌放弃旧曲自愈/预热：不取消的话旧曲降档梯子继续打网关，
     * 与新曲解析并行（一首歌两条解析链、触发限流），且 recoveryJob
     * 占着「单一 recovery」名额，新曲的播放错误会被 onPlayerError
     * 当并发错误吞掉、干转圈没人收尾。setQueue 本就取消这两者，
     * 队列内手动切歌同口径。
     */
    private fun abandonRecoveryForManualMove() {
        recoveryJob?.cancel()
        warmUpJob?.cancel()
    }

    override fun playAt(index: Int) {
        if (isReleased) return
        val queue = _state.value.queue
        if (index !in queue.indices) return
        // 队列页点当前曲：toggle 暂停/继续，不从头重播
        if (index == _state.value.index && _state.value.currentSong != null) {
            toggle()
            return
        }
        if (queuePending) {
            // Exo 里还是旧队列：按新队列重建，别对旧队列 seek
            setQueue(queue, index)
            return
        }
        abandonRecoveryForManualMove()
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
        if (isReleased) return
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

    override fun next() {
        if (isReleased) return
        if (queuePending) {
            val snapshot = _state.value
            if (snapshot.queue.size > 1) {
                val target = (snapshot.index + 1) % snapshot.queue.size
                setQueue(snapshot.queue, target)
            }
            return
        }
        // 先按界面模式对齐再问 hasNext：Exo repeat 被外部改关时
        // 队尾 hasNext=false，手动下一首会成空操作（同自愈跳歌口径）
        applyPlayMode(_state.value.playMode)
        if (!exoPlayer.hasNextMediaItem()) return
        abandonRecoveryForManualMove()
        exoPlayer.seekToNextMediaItem()
        startPlayback()
        prefetchAhead()
    }

    override fun previous() {
        if (isReleased) return
        if (queuePending) {
            val snapshot = _state.value
            if (snapshot.queue.size > 1) {
                val target = (snapshot.index - 1 + snapshot.queue.size) % snapshot.queue.size
                setQueue(snapshot.queue, target)
            }
            return
        }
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

    /**
     * 曲内 seek 的唯一下发点：波形锚点 + 分析重置与 seek 本身绑死，
     * 漏一处就会出现波形落错桶/响度串段。
     * [resetAnalysis]=false 给静音裁剪/A-B 这类内部小跳用：它们跳的是
     * 同一首的已知位置，清掉刚测的 Integrated/频谱纯属自伤；
     * 用户 seek/重播则清（新段重新测）。
     */
    private fun seekInternal(targetMs: Long, resetAnalysis: Boolean = true) {
        val duration = waveformTargetDurationMs.takeIf { it > 0L }
            ?: exoPlayer.duration.takeIf { it > 0L }
            ?: _state.value.durationMs
        if (duration > 0L) {
            waveformTargetDurationMs = duration
            spectrumProcessor.setWaveformTarget(duration, targetMs)
        }
        if (resetAnalysis) spectrumProcessor.resetAnalysis()
        exoPlayer.seekTo(targetMs)
    }

    override fun seekTo(positionMs: Long) {
        if (isReleased) return
        if (queuePending) {
            pendingSeekMs = positionMs.coerceAtLeast(0L)
            updateState { it.copy(positionMs = pendingSeekMs ?: 0L, isCompleted = false) }
            return
        }
        val duration = exoPlayer.duration.takeIf { it > 0L }
        val target = if (duration != null) {
            positionMs.coerceIn(0L, duration)
        } else {
            positionMs.coerceAtLeast(0L)
        }
        seekInternal(target)
        // seek 后包络按新位置重算：跳出淡出区立刻满音量，跳进淡出区按剩余给
        fadeInJob?.cancel()
        val fadeMs = featureOptions.crossfadeMs
        setEnvelopeVolume(
            if (fadeMs > 0 && duration != null) {
                PlaybackFeatureMath.fadeOutVolume(duration - target, fadeMs)
            } else {
                1f
            },
        )
        updateState { it.copy(positionMs = target, isCompleted = false) }
        // 暂停态拖动也要落盘，杀进程不丢进度
        persist()
    }

    override fun setQuality(quality: AudioQuality) {
        if (isReleased || this.quality == quality) return
        this.quality = quality
        // 用户换了音质：所有按歌降档的记录作废
        effectiveQuality.clear()
        val gen = queueGen
        val qGen = ++qualityGen
        val switching = _state.value.queue.isNotEmpty()
        updateState {
            it.copy(
                quality = quality,
                // 旧档位的实际音质在新档位落地前不能继续冒充
                actualQuality = if (switching) null else it.actualQuality,
                isQualitySwitching = switching,
            )
        }
        if (!queuePending && _state.value.queue.isNotEmpty()) {
            scope.launch { applyQualityChange(gen, qGen) }
        }
        // queuePending 时 setQueue 的解析循环会按新音质重解析首曲，这里不用重建
        persist()
    }

    /** 新音质解析落地：失败保留旧流，过期（切歌/换队列/又切音质）直接作废 */
    private suspend fun applyQualityChange(gen: Long, qGen: Long) {
        val song = _state.value.currentSong
        if (song == null) {
            if (qGen == qualityGen) updateState { it.copy(isQualitySwitching = false) }
            return
        }
        // 省流量封顶时按封顶档解析：用户档位只记意图，不绕过封顶费流量
        val outcome = resolveCatching(song, qualityFor(song), force = true)
        if (outcome.cached == null &&
            gen == queueGen && qGen == qualityGen && !isReleased
        ) {
            // 新档解析失败：保留旧流继续播、如实报错，不 rebuild
            // 进懒解析再把整链重跑一遍
            updateState {
                it.copy(
                    isQualitySwitching = false,
                    error = "音质切换失败：${outcome.error ?: "解析失败"}",
                )
            }
            return
        }
        // 等待期间切歌/暂停/seek/换队列/又切音质：完成时重读现状，
        // 绝不拿过期快照把用户拽回旧歌旧进度、或把暂停复活。
        // 被更新的切音质取代时不关指示——新那次落地时会关。
        if (gen != queueGen || qGen != qualityGen || isReleased || queuePending) return
        val snapshot = _state.value
        // 队列内切歌不换代次：解析的是旧曲、当前已是新曲时绝不能把
        // 旧曲直链塞进新曲的 MediaItem（播 A 的音频挂 B 的标题）。
        // 新曲起播时已按新音质解析，这里只关切换指示。
        if (snapshot.currentSong?.let { keyOf(it) } != keyOf(song)) {
            updateState { it.copy(isQualitySwitching = false) }
            return
        }
        val index = exoPlayer.currentMediaItemIndex
        if (index !in snapshot.queue.indices) {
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
        if (isReleased) return
        // EQ 挂在音频抽头的 C 会话上，所以这里只是把参数下发
        val safeGains = gainsDb.map { if (it.isFinite()) it else 0f }.toFloatArray()
        spectrumProcessor.setEq(enabled, safeGains)
        // 拖动绘制时每秒几十次下发：只进引擎，落盘等松手 commit，避免写盘抖动
        if (!persist) return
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
        if (isReleased) return
        val safeMode = mode.coerceIn(0, 3)
        val safeAmount = if (amount.isFinite()) amount.coerceIn(0f, 1f) else 0f
        val safeSpeed = if (speedHz.isFinite()) speedHz.coerceAtLeast(0f) else 0f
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
        if (isReleased) return
        val safeDry = if (dry.isFinite()) dry.coerceIn(0f, 2f) else 1f
        val safeWetGain = if (wetGain.isFinite()) wetGain.coerceIn(0f, 2.4f) else 0f
        spectrumProcessor.setReverbMix(safeDry, safeWetGain)
        persistEffectOptions { it.copy(reverbDry = safeDry, reverbWetGain = safeWetGain) }
    }


    override fun setReverb(preset: Int, wet: Float, irWav: ByteArray?) {
        if (isReleased) return
        // 选内置房间 = 切回内置 IR 来源（合成/导入 IR 让位）。
        // IR 在这里读：换房间就该由播放链路负责装载，不该依赖界面层先读到。
        // 只在**换了 IR 身份**时才重装 —— 拖混响量推子每帧都会发一次
        // ReverbChanged，每次都重建分区等于在音频线程门口砸门。
        val irKey = if (preset <= 0) "off" else "builtin:$preset"
        val needIr = irKey != lastIrKey
        val wav = when {
            irWav != null -> irWav
            needIr -> ReverbIr.read(appContext, preset)
            else -> null
        }
        if (needIr || preset <= 0) {
            irLoaded = wav != null
            lastIrKey = irKey
        }
        spectrumProcessor.setReverb(preset, wet, wav)
        persistEffectOptions {
            it.copy(
                reverbPreset = preset.coerceIn(0, AudioEffectOptions.MAX_REVERB_PRESET),
                reverbWet = if (wet.isFinite()) wet.coerceIn(0f, 1f) else it.reverbWet,
                irSourceKind = AudioEffectOptions.IR_SOURCE_BUILTIN,
            )
        }
        updateState {
            it.copy(
                irSourceKind = AudioEffectOptions.IR_SOURCE_BUILTIN,
                irLabel = null,
            )
        }
        /*
         * 换房间时把「这间房校准好的干湿量」一起套上（老项目的 mainGain / sendGain）。
         * 顺序必须在 setReverb 之后：setReverb 会按推子值重算 wetGain，会覆盖掉。
         * 拖推子时（needIr == false）不碰，用户的调整优先。
         * 房间校准值也落盘：只调 setReverb 没跟 setReverbMix 的调用方，
         * 重启恢复时也要拿到同一组干/湿，而不是上一间房的残留。
         * （恢复路径随后会再下发用户存的干/湿覆盖这里，顺序见 restoreAudioEffects。）
         */
        if (needIr) {
            ReverbIr.room(preset)?.let { room ->
                spectrumProcessor.setReverbMix(room.dry, room.wet)
                persistEffectOptions { it.copy(reverbDry = room.dry, reverbWetGain = room.wet) }
            }
        }
    }

    /**
     * 只调效果量不换 IR：合成/导入 IR 激活时播放页推子走这里。
     * 处理器 setReverb 不带 wav 时不重装 IR，只更新 preset/wet 与
     * wetGain 换算；preset 用当前载体值（自定义 IR 时为大厅 3）。
     */
    override fun setReverbWet(wet: Float) {
        if (isReleased) return
        val safeWet = if (wet.isFinite()) wet.coerceIn(0f, 1f) else return
        spectrumProcessor.setReverb(effectOptions.reverbPreset, safeWet)
        persistEffectOptions { it.copy(reverbWet = safeWet) }
    }

    /**
     * 切换到合成场馆 / 导入 IR（IR 库试听）。
     * 合成 IR 现场参数化生成（确定性，见 IrLibrary），导入 IR 从
     * IrLibraryStore 读已校验归一化的文件；解析不到就如实返回
     * false 且当前混响原样保留。载体 preset 固定大厅（3）驱动
     * 卷积路径，来源与显示名单独持久化，界面不冒充内置房间。
     * 干湿套场馆校准值（导入 IR 用中性值），之后用户推子优先。
     */
    override fun setCustomIr(
        kind: Int,
        synthId: String?,
        importedId: String?,
    ): Boolean {
        if (isReleased) return false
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
                irSynthId = if (kind == AudioEffectOptions.IR_SOURCE_SYNTH) {
                    synthId
                } else {
                    it.irSynthId
                },
                irImportedId = if (kind == AudioEffectOptions.IR_SOURCE_IMPORTED) {
                    importedId
                } else {
                    it.irImportedId
                },
                irImportedName = if (kind == AudioEffectOptions.IR_SOURCE_IMPORTED) {
                    source.label
                } else {
                    it.irImportedName
                },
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


    /**
     * 头追空间音频：可用时才启动传感器。
     * 传感器线程只做数学 + 一次 JNI 下发（见 HeadTracker），音频线程不受影响。
     */
    /**
     * 升频：0 = 关；96_000 / 192_000 = 目标输出率。
     * 改完要强制重建音频管道才会生效，所以这里顺手 seek 回当前位置（会有极短静音）。
     */
    override fun setHiresTarget(targetRate: Int) {
        if (isReleased) return
        // 只认约定的两档，任意正值（如 500k）会让 sink 打开失败
        val next = when (targetRate) { 96_000, 192_000 -> targetRate else -> 0 }
        persistEffectOptions { it.copy(hiresTarget = next) }
        // 直通期间升频被旁路钉在 0：只记意图，退出直通时 applyBitPerfect 恢复
        if (bitPerfectActive) return
        if (hiresProcessor.targetRate == next) return
        hiresProcessor.targetRate = next
        if (!isReleased) {
            // 触发一次管道重建：seek 到当前位置，AudioSink 会重新 configure
            val position = exoPlayer.currentPosition.coerceAtLeast(0L)
            exoPlayer.seekTo(position)
        }
    }

    // ---------------------------------------------------------------- USB DAC 直通 / DoP

    override fun setUsbBitPerfect(enabled: Boolean) {
        if (isReleased) return
        persistEffectOptions { it.copy(usbBitPerfectEnabled = enabled) }
        applyBitPerfect(rebuildPipeline = true)
    }

    override fun setDopEnabled(enabled: Boolean) {
        if (isReleased) return
        persistEffectOptions { it.copy(dopEnabled = enabled) }
        refreshBitPerfectState()
        // 当前曲是 DSD 时格式（PCM/DoP 载波）要重建才切换；非 DSD 下一首自然生效
        if (currentSongIsDsd() && !queuePending && exoPlayer.mediaItemCount > 0) {
            rebuildCurrent()
        }
    }

    /** DAC 插拔/能力变化：更新设备并重新判定；生效状态翻转时重建管道 */
    private fun onUsbDacChanged(
        capability: UsbDacCapability?,
        info: AudioDeviceInfo?,
    ) {
        usbDac = capability
        usbDacInfo = info
        if (!isReleased) applyBitPerfect(rebuildPipeline = true)
    }

    /**
     * 直通落地的唯一下发点：旁路开关、路由偏好、增益/音量钉位、状态刷新。
     * 生效 = 开关开且 DAC 在场；无设备时全部不旁路（不为不存在的 DAC
     * 降级外放/耳机），界面显示未生效。
     */
    private fun applyBitPerfect(rebuildPipeline: Boolean) {
        val active = effectOptions.usbBitPerfectEnabled && usbDac != null
        val wasActive = bitPerfectActive
        bitPerfectActive = active
        spectrumProcessor.bypassEffects = active
        spatialProcessor.bypass = active
        personalHrtfProcessor.bypass = active
        balanceProcessor.bypass = active
        processorChain.setBypass(active)
        hiresProcessor.targetRate = if (active) 0 else effectOptions.hiresTarget
        runCatching {
            exoPlayer.setPreferredAudioDevice(if (active) usbDacInfo else null)
        }
        if (active) {
            // 淡化包络清零：退出直通时不残留半路音量
            fadeInJob?.cancel()
            envelopeVolume = 1f
        }
        applyGainChain()
        applyVolume()
        refreshBitPerfectState()
        if (!rebuildPipeline || wasActive == active || isReleased ||
            queuePending || exoPlayer.mediaItemCount == 0
        ) {
            return
        }
        if (effectOptions.dopEnabled && currentSongIsDsd()) {
            // DSD 格式可能在 PCM/DoP 间切换，必须重建源（seek 不换 Extractor 格式）
            rebuildCurrent()
        } else {
            // seek 到当前位置触发管道重建：旁路处理器的 configure(NOT_SET) 才生效
            exoPlayer.seekTo(exoPlayer.currentPosition.coerceAtLeast(0L))
        }
    }

    private fun currentSongIsDsd(): Boolean {
        val song = _state.value.currentSong ?: return false
        return lastDsdSongKey == keyOf(song)
    }

    /**
     * Extractor 解析到 DSD 流时回调（Loader 线程）：记录流信息供状态显示，
     * 并按「DoP 意图 + 直通生效 + DAC 报告载波率/24bit + 系统版本」判定。
     * 任一不满足就转 PCM，原因进状态文案，不假装 DoP 在跑。
     */
    private fun decideDop(info: DsdStreamInfo): Boolean {
        lastDsdInfo = info
        lastDsdSongKey = _state.value.currentSong?.let { keyOf(it) }
        refreshBitPerfectState()
        if (!effectOptions.dopEnabled) return false
        return BitPerfectLogic.dopAvailability(
            bitPerfectActive = bitPerfectActive,
            device = usbDac,
            carrierRate = info.dopCarrierRate,
            sdkInt = UsbDacMonitor.sdkInt,
        ).first
    }

    /** 组装直通状态进 PlaybackState（设备/格式/开关任一变化都走这里） */
    private fun refreshBitPerfectState() {
        if (isReleased) return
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
        if (_state.value.bitPerfect != next) {
            updateState { it.copy(bitPerfect = next) }
        }
    }

    override fun setHrtf(enabled: Boolean): Boolean {
        if (isReleased) return false
        val ok = spectrumProcessor.setHrtf(enabled)
        if (ok && enabled) {
            headTracker.start()
        } else if (!headTrackingOn) {
            // 传感器与头部追踪共用：头追还开着就不能注销
            headTracker.stop()
        }
        // 只持久化意图：重启不自动开（传感器/耳机状态每次不同），
        // 界面靠 hrtfPendingRestore 提示手动打开；开成功/主动关掉后提示消失。
        // 开失败（不可用）不记意图——记了也只会每次启动都提示一个开不了的开关。
        val actuallyOn = enabled && ok
        persistEffectOptions { it.copy(hrtfWanted = actuallyOn) }
        updateState {
            it.copy(hrtfEnabled = actuallyOn, hrtfPendingRestore = false)
        }
        return ok
    }

    override fun setHrtfListener(values: FloatArray) {
        if (isReleased || values.size < 9 || values.any { !it.isFinite() }) return
        spectrumProcessor.setHrtfListener(values)
    }





    override fun setVinyl(
        enabled: Boolean,
        amount: Float,
        tube: Boolean,
        noise: Boolean,
        wow: Boolean,
    ) {
        if (isReleased) return
        val safeAmount = if (amount.isFinite()) amount.coerceIn(0f, 1f) else 0f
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
        if (isReleased) return
        // NaN 过 coerceIn 还是 NaN，乘到每个样本上就是整首静音/爆音
        val safe = if (gain.isFinite()) gain else 1f
        val clamped = safe.coerceIn(SpectrumAudioProcessor.MIN_GAIN, SpectrumAudioProcessor.MAX_GAIN)
        masterGain = clamped
        applyGainChain()
        updateState { it.copy(gain = clamped) }
        // 主增益以音效偏好为准落盘：播放快照只在有队列时写，
        // 空队列时改增益以前存不下、重启就回 100%
        persistEffectOptions { it.copy(masterGain = clamped) }
        persist()
    }

    /**
     * 主增益 + 响度增益的唯一下发点。
     *
     * 以前 allowSampleModification 从未置 true，主增益是死设置；
     * 现在主增益偏离 1 或响度均衡开着时才允许改样本，两者都关时逐字节直通。
     * 合成增益恒 >0（dB 换算），满足 C 层增益契约，绝不用 gain=0 静音。
     */
    private fun applyGainChain() {
        if (bitPerfectActive) {
            // 直通：增益钉 1.0 且不许改样本（主增益/响度/听力上限全部旁路，
            // 界面明示听力上限同时失效）。增益契约 gain<=0/NaN 回退 1.0 在此恒满足。
            spectrumProcessor.gain = 1f
            spectrumProcessor.allowSampleModification = false
            return
        }
        val loudnessDb = if (featureOptions.loudnessEnabled) loudnessGainDbCurrent else 0f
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

    /**
     * 冷启动恢复音效（init 里、第一次 prepare 之前调用）。
     *
     * 顺序：主增益（init 已 applyGainChain）→ EQ → 混响房间 → 干/湿双音量
     * → 环绕 → Vinyl → Hi-Res。干/湿必须在换房间之后：setReverb 换房间时
     * 会套房间校准值，之后再下发用户存的干/湿才不会被覆盖。
     * Hi-Res 直接写处理器目标率、不走 setHiresTarget 的 seek 重建——
     * 管道还没建，第一次 configure 自然按目标率开。
     * HRTF 不恢复开启（传感器/耳机状态每次不同），只留 hrtfPendingRestore 提示。
     */
    private fun restoreAudioEffects() {
        val options = effectOptions
        setEq(
            options.eqEnabled,
            options.eqGainsDb.toFloatArray(),
            options.eqPresetName,
            options.eqCustomName,
        )
        if (options.irSourceKind != AudioEffectOptions.IR_SOURCE_BUILTIN) {
            // 合成/导入 IR 恢复：先装 IR（套校准干湿），再下发用户存的
            // 效果量与干/湿覆盖校准值。IR 解析不到（文件被删等）如实
            // 回退内置载体房间，不假装自定义 IR 还在。
            val restored = setCustomIr(
                options.irSourceKind, options.irSynthId, options.irImportedId,
            )
            if (restored) {
                setReverbWet(options.reverbWet)
                setReverbMix(options.reverbDry, options.reverbWetGain)
            } else if (options.reverbPreset != 0) {
                setReverb(options.reverbPreset, options.reverbWet)
                setReverbMix(options.reverbDry, options.reverbWetGain)
            }
        } else if (options.reverbPreset != 0) {
            setReverb(options.reverbPreset, options.reverbWet)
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
        hiresProcessor.targetRate =
            if (options.usbBitPerfectEnabled) 0 else options.hiresTarget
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
        if (isReleased) return
        persistFeatureOptions { it.copy(speed = speed) }
        applyPlaybackParameters()
        updateState { it.copy(speed = featureOptions.speed) }
    }

    /**
     * 瞬时倍速：不写 featureOptions/偏好，只改 ExoPlayer 参数
     * （音频链 applyPlaybackParameters 会把 speed 分发给 Sonic/
     * 声码器，保调不变）。切歌重建时 applyPlaybackParameters 会
     * 按持久倍速恢复，变速训练的 tick 会在 250ms 内重新下发，
     * 自愈。状态里的 speed 同步为瞬时值，界面显示真实倍速。
     */
    override fun setSpeedTransient(speed: Float) {
        if (isReleased) return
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
        if (isReleased) return
        persistFeatureOptions { it.copy(pitchSemitones = semitones) }
        applyPlaybackParameters()
        updateState { it.copy(pitchSemitones = featureOptions.pitchSemitones) }
    }

    override fun setCrossfadeMs(ms: Int) {
        if (isReleased) return
        persistFeatureOptions { it.copy(crossfadeMs = ms) }
        if (featureOptions.crossfadeMs <= 0) {
            fadeInJob?.cancel()
            setEnvelopeVolume(1f)
        }
        updateState { it.copy(crossfadeMs = featureOptions.crossfadeMs) }
    }

    override fun setGaplessEnabled(enabled: Boolean) {
        if (isReleased) return
        persistFeatureOptions { it.copy(gaplessEnabled = enabled) }
        updateState { it.copy(gaplessEnabled = enabled) }
        if (enabled) prefetchAhead()
    }

    override fun setLoudness(enabled: Boolean, targetDb: Float) {
        if (isReleased) return
        persistFeatureOptions { it.copy(loudnessEnabled = enabled, loudnessTargetDb = targetDb) }
        if (!enabled) loudnessGainDbCurrent = 0f
        applyGainChain()
        updateState {
            it.copy(
                loudnessEnabled = featureOptions.loudnessEnabled,
                loudnessTargetDb = featureOptions.loudnessTargetDb,
                loudnessGainDb = if (enabled) loudnessGainDbCurrent else null,
            )
        }
    }

    override fun setHearingCap(enabled: Boolean, capDb: Float) {
        if (isReleased) return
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

    /**
     * 人声（伴奏/增强）：下发处理器 + 持久化音效偏好。
     * 未启用过时原唱零延迟；启用后常驻约 46ms 延迟线（见 audio_engine.h），
     * 歌词时钟不补偿（小于 tick 与行粒度）。
     */
    override fun setVocal(mode: Int, strength: Float) {
        if (isReleased) return
        val safeMode = mode.coerceIn(0, 2)
        val safeStrength = if (strength.isFinite()) strength.coerceIn(0f, 1f) else 0.8f
        spectrumProcessor.setVocal(safeMode, safeStrength)
        persistEffectOptions { it.copy(vocalMode = safeMode, vocalStrength = safeStrength) }
        updateState { it.copy(vocalMode = safeMode, vocalStrength = safeStrength) }
    }

    /**
     * 耳机校正 EQ：下发处理器 + 持久化音效偏好。
     * 型号 id 越界时钳到目录范围（native 另有拒绝兜底，不会假开错型号）。
     */
    override fun setHeadphoneEq(enabled: Boolean, profile: Int, strength: Float) {
        if (isReleased) return
        val safeProfile = profile.coerceIn(
            0,
            com.yieyu.core.nativebridge.NativeHeadphoneEq.PROFILES.lastIndex,
        )
        val safeStrength = if (strength.isFinite()) strength.coerceIn(0f, 1f) else 1f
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

    /**
     * 四段压缩 + 激励器：下发处理器 + 持久化音效偏好。
     * 参数先经 NativeMultiband.Params.normalized 钳制（非有限回退平坦），
     * preset 只做高亮标记，声音由显式参数决定。
     */
    override fun setMultiband(
        enabled: Boolean,
        preset: Int,
        gainDb: List<Float>,
        thresholdDb: List<Float>,
        ratio: List<Float>,
        exciter: Float,
    ) {
        if (isReleased) return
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

    /**
     * 动态范围扩展器：下发处理器 + 持久化音效偏好。
     * 参数先经 NativeExpander.Params.normalized 钳制（非有限回退默认）。
     * 挂在 EQ 后、多段压缩前，与多段压缩可共存但方向相反（界面标注）。
     */
    override fun setExpander(
        enabled: Boolean,
        mode: Int,
        thresholdDb: Float,
        ratio: Float,
        attackMs: Float,
        releaseMs: Float,
    ) {
        if (isReleased) return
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

    /**
     * 房间声学修正 EQ：下发处理器（强度缩放后的曲线）+ 持久化。
     * 原始曲线与强度分开存，拖强度推子不改测量结果本身；
     * 增益钳在 -12..+6dB（防爆音限幅，与 RoomCorrection 一致）。
     */
    override fun setRoomEq(
        enabled: Boolean,
        profileName: String?,
        gainsDb: List<Float>,
        strength: Float,
    ) {
        if (isReleased) return
        val safeStrength = if (strength.isFinite()) {
            strength.coerceIn(0f, 1f)
        } else {
            1f
        }
        val safeGains = List(AudioEffectOptions.EQ_BAND_COUNT) { index ->
            val db = gainsDb.getOrNull(index) ?: 0f
            if (db.isFinite()) db.coerceIn(-12f, 6f) else 0f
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

    /**
     * 高质量变速/变调开关：链内路由 Sonic ↔ 相位声码器，立即生效。
     * 进度公式两条路一致，切换不跳进度；听感延迟差约 93ms（44.1k）。
     */
    override fun setHqStretch(enabled: Boolean) {
        if (isReleased) return
        processorChain.setHqEnabled(enabled)
        persistFeatureOptions { it.copy(hqStretch = enabled) }
        updateState { it.copy(hqStretch = enabled) }
    }

    /** Crossfeed 串音：下发处理器 + 持久化音效偏好 */
    override fun setCrossfeed(strength: Float) {
        if (isReleased) return
        val safeStrength = if (strength.isFinite()) strength.coerceIn(0f, 1f) else 0f
        spectrumProcessor.setCrossfeed(safeStrength)
        persistEffectOptions { it.copy(crossfeedStrength = safeStrength) }
        updateState { it.copy(crossfeedStrength = safeStrength) }
    }

    /** 8D 旋转：下发处理器 + 持久化音效偏好 */
    override fun setOrbit8d(enabled: Boolean, speedHz: Float, strength: Float) {
        if (isReleased) return
        val safeSpeed = if (speedHz.isFinite()) {
            speedHz.coerceIn(0.02f, 0.5f)
        } else {
            0.08f
        }
        val safeStrength = if (strength.isFinite()) strength.coerceIn(0f, 1f) else 0.8f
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
        if (isReleased) null else spectrumProcessor.analyzeStereo()

    /**
     * 空间声场手动定位：下发处理器（逐采样平滑，拖动跟手无拉链噪声）。
     * persist=false 是拖动预览不落盘，松手提交时落盘。
     */
    override fun setSpatialPlacement(
        enabled: Boolean,
        x: Float,
        y: Float,
        persist: Boolean,
    ) {
        if (isReleased) return
        val safeX = if (x.isFinite()) x.coerceIn(-1f, 1f) else 0f
        val safeY = if (y.isFinite()) y.coerceIn(-1f, 1f) else 0f
        spatialState = SpatialPlacementState(enabled, safeX, safeY)
        if (persist) spatialPlacementStore.save(spatialState)
        applySpatialChain()
        updateState {
            it.copy(spatialEnabled = enabled, spatialX = safeX, spatialY = safeY)
        }
    }

    /**
     * 声场链唯一合成点：手动锚点 × 头部追踪相对方位 → 空间处理器参数，
     * 相对方位 → 个人 HRTF 处理器。任何一侧变化都走这里，
     * 不许各 setter 直写处理器互相覆盖。
     */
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
            profile = if (options.personalHrtfAbPersonal) {
                PersonalHrtfProfile(
                    headCircumferenceCm = options.personalHrtfHeadCircumferenceCm,
                    earHeightMm = options.personalHrtfEarHeightMm,
                    earWidthMm = options.personalHrtfEarWidthMm,
                )
            } else {
                PersonalHrtfProfile.GENERIC
            },
            azimuthRad = result.azimuthRad,
        )
    }

    override fun setHeadTracking(enabled: Boolean, sensitivity: Float): Boolean {
        if (isReleased) return false
        headTrackingSensitivity = HeadTrackingLogic.clampSensitivity(sensitivity)
        if (enabled && !headTracker.available) {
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
        if (enabled && !wasOn) {
            // 开启即校准：当前朝向为正前，平滑器归零不跳变。
            // 已开着时重复调用（调灵敏度）不重新校准、不重启传感器。
            headYawSmoother.reset()
            smoothedHeadYawRad = 0f
            lastHeadPoseNanos = 0L
            _headYawDegrees.value = 0f
            headTracker.start()
            headTracker.recalibrate()
        } else if (!enabled && wasOn && !_state.value.hrtfEnabled) {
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
        if (isReleased || !headTrackingOn) return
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
        if (isReleased) return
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
        if (persist) {
            persistEffectOptions(transform)
        } else {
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
        val saved = if (state.dataSaverActive) {
            DataUsageLogic.savedEstimate(
                cappedBytes = bytes,
                userQuality = state.quality,
                cappedQuality = state.dataSaverQuality,
            )
        } else {
            0L
        }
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
        if (isReleased) return
        val safeDeclip = if (declipStrength.isFinite()) {
            declipStrength.coerceIn(0f, 1f)
        } else {
            0.7f
        }
        val safeDenoise = if (denoiseStrength.isFinite()) {
            denoiseStrength.coerceIn(0f, 1f)
        } else {
            0.5f
        }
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
        if (isReleased) return
        persistFeatureOptions { it.copy(silenceTrimEnabled = enabled) }
        updateState { it.copy(silenceTrimEnabled = enabled) }
    }

    // ---------------------------------------------------------------- 平衡/单耳/播客/倒放

    /** 左右平衡 + 单耳混音：下发处理器（下一块缓冲生效）+ 持久化音效偏好 */
    override fun setChannelBalance(balance: Float, monoMode: MonoMode) {
        if (isReleased) return
        balanceProcessor.set(balance, monoMode)
        val safeBalance = balanceProcessor.balance
        persistEffectOptions {
            it.copy(channelBalance = safeBalance, monoMode = monoMode.ordinal)
        }
        updateState { it.copy(channelBalance = safeBalance, monoMode = monoMode) }
    }

    /**
     * 播客模式开关：跳过静音立即下发；开播客顺带开高质量变速
     * （人声倍速保清晰，之后用户可单独关，关播客不回滚倍速设置）。
     * 开/关都刷新当前曲的书签/章节展示（关时清空，不留旧数据冒充）。
     */
    override fun setPodcastMode(enabled: Boolean, skipSilence: Boolean) {
        if (isReleased) return
        persistFeatureOptions {
            it.copy(podcastMode = enabled, podcastSkipSilence = skipSilence)
        }
        applySkipSilence()
        updateState { it.copy(podcastMode = enabled, podcastSkipSilence = skipSilence) }
        if (enabled && !featureOptions.hqStretch) setHqStretch(true)
        refreshPodcastStateForCurrent()
    }

    /** 跳过静音唯一下发点：只在播客模式下生效，听歌时不跳 */
    private fun applySkipSilence() {
        runCatching {
            exoPlayer.skipSilenceEnabled =
                featureOptions.podcastMode && featureOptions.podcastSkipSilence
        }
    }

    override fun addPodcastBookmark(note: String): Boolean {
        if (isReleased || !featureOptions.podcastMode) return false
        val song = _state.value.currentSong ?: return false
        if (!song.isLocalFile()) return false
        val added = podcastStore.addBookmark(
            song, exoPlayer.currentPosition.coerceAtLeast(0L), note,
        )
        if (added) refreshPodcastStateForCurrent()
        return added
    }

    override fun removePodcastBookmark(positionMs: Long) {
        val song = _state.value.currentSong ?: return
        podcastStore.removeBookmark(song.id, positionMs)
        refreshPodcastStateForCurrent()
    }

    override fun addPodcastChapter(title: String): Boolean {
        if (isReleased || !featureOptions.podcastMode) return false
        val song = _state.value.currentSong ?: return false
        if (!song.isLocalFile()) return false
        val added = podcastStore.addChapter(
            song,
            exoPlayer.currentPosition.coerceAtLeast(0L),
            title,
            embedded = _state.value.podcastChapters.filter { it.embedded },
        )
        if (added) refreshPodcastStateForCurrent()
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

    /**
     * 定点播放（倒放切入/退出保内容点）：同曲直接 seek，
     * 异曲走 setQueue 并寄存起始进度（首曲落地时带上）。
     */
    override fun playAtPosition(song: Song, queue: List<Song>, startPositionMs: Long) {
        if (isReleased) return
        val current = _state.value.currentSong
        if (current != null && keyOf(current) == keyOf(song) &&
            _state.value.queue.isNotEmpty()
        ) {
            seekTo(startPositionMs)
            resume()
            return
        }
        nextQueueSeekMs = startPositionMs.coerceAtLeast(0L)
        play(song, queue)
    }

    /** 当前曲的书签/章节进状态：书签同步读存储，内嵌章节 IO 读文件头后合并 */
    private fun refreshPodcastStateForCurrent() {
        val song = _state.value.currentSong
        if (!featureOptions.podcastMode || song == null || !song.isLocalFile()) {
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
        val shown = _state.value
        if (shown.podcastBookmarks.isEmpty() && shown.podcastChapters.isEmpty()) return
        updateState {
            it.copy(podcastBookmarks = emptyList(), podcastChapters = emptyList())
        }
    }

    /** 内嵌章节 IO 读完后与手动章节合并；切歌/关播客后旧结果作废，不串到新歌上 */
    private fun loadEmbeddedChapters(song: Song) {
        val songKey = keyOf(song)
        val embedded = podcastStore.loadEmbeddedChapters(song)
        if (isReleased || !featureOptions.podcastMode) return
        if (_state.value.currentSong?.let { keyOf(it) } != songKey) return
        val manual = podcastStore.entry(song.id)?.chapters ?: emptyList()
        updateState {
            it.copy(podcastChapters = PodcastLogic.mergeChapters(embedded, manual))
        }
    }

    /** 播客进度落盘（模式开 + 本地/已下载才记；存储层再判一次本地） */
    private fun recordPodcastProgress(song: Song?, positionMs: Long, durationMs: Long) {
        if (!featureOptions.podcastMode || song == null || !song.isLocalFile()) return
        podcastStore.recordProgress(song, positionMs, durationMs)
    }

    /** 上次播客进度记录时刻（ticker 节流，5 秒落一次盘） */
    private var lastPodcastRecordMs = 0L

    // ---------------------------------------------------------------- 车载歌词 / 省流量

    override fun setCarLyricMode(mode: CarLyricMode) {
        if (isReleased) return
        persistFeatureOptions { it.copy(carLyricMode = mode) }
        sessionPlayer.setMode(mode)
        updateState { it.copy(carLyricMode = mode) }
    }

    override fun setCarLyricLine(line: String?, songKey: String?) {
        if (isReleased) return
        sessionPlayer.setLyricLine(line, songKey)
    }

    override fun setIslandLyric(json: String?, songKey: String?) {
        if (isReleased) return
        sessionPlayer.setIslandLyric(json, songKey)
    }

    override fun setDataSaver(enabled: Boolean, quality: AudioQuality) {
        if (isReleased) return
        val wasEffective = featureOptions.effectiveQuality(this.quality, meteredNetwork)
        persistFeatureOptions { it.copy(dataSaverEnabled = enabled, dataSaverQuality = quality) }
        updateState {
            it.copy(
                dataSaverEnabled = featureOptions.dataSaverEnabled,
                dataSaverQuality = featureOptions.dataSaverQuality,
            )
        }
        // 比较封顶后的实际档位：封顶中改上限（128k→320k）也要刷新下一首
        if (featureOptions.effectiveQuality(this.quality, meteredNetwork) != wasEffective) {
            onDataSaverCapChanged()
        }
    }

    /**
     * 省流量封顶开始/结束（开关、档位或网络变化触发）：
     * 当前曲**不打断**（已缓冲的流继续播完），只让之后解析的歌换档——
     * 1. 按歌降档记录作废（那是旧封顶状态下的档位）；
     * 2. 下一首若已被无缝确保成真实直链，换回懒解析地址，否则它会绕过封顶
     *    按旧档位播（换的不是当前曲，不影响正在播的）；
     * 3. 按新档位重新预取。
     */
    private fun onDataSaverCapChanged() {
        effectiveQuality.clear()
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
        if (nextIsDirectStream) {
            exoPlayer.replaceMediaItem(
                nextIndex,
                toMediaItem(nextIndex, snapshot.queue[nextIndex]),
            )
        }
        prefetchAhead()
    }

    // ---------------------------------------------------------------- 定时关闭

    override fun setSleepTimer(minutes: Int?, stopAfterCurrent: Boolean) {
        if (isReleased) return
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
        while (currentCoroutineContext().isActive) {
            val remaining = deadlineMs - SystemClock.elapsedRealtime()
            if (remaining <= 0L) break
            updateState { it.copy(sleepRemainingMs = remaining) }
            delay(minOf(1_000L, remaining))
        }
        if (!currentCoroutineContext().isActive || isReleased) return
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
        if (isReleased) return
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
        if (isReleased) return
        val song = _state.value.currentSong ?: return
        val a = _state.value.abLoopA ?: return
        if (abLoopKey != keyOf(song)) return
        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
        if (pos <= a + AB_MIN_SPAN_MS) return
        updateState { it.copy(abLoopB = pos) }
    }

    override fun clearAbLoop() = clearAbLoopInternal()

    private fun clearAbLoopInternal() {
        abLoopKey = null
        if (_state.value.abLoopA != null || _state.value.abLoopB != null) {
            updateState { it.copy(abLoopA = null, abLoopB = null) }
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
        if (!isReleased) {
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
        }
        effectiveQuality.clear()
        cancelSleepTimer()
        clearAbLoopInternal()
        fadeInJob?.cancel()
        if (!isReleased) setEnvelopeVolume(1f)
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
        if (isReleased) return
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

    /**
     * 只查缓存 —— 这个方法跑在 ExoPlayer 的 Loader 线程上，
     * **绝对不允许**出现网络/阻塞调用（旧实现就是在这里 runBlocking）。
     */
    private fun resolveFromCache(dataSpec: DataSpec): DataSpec {
        // 已经是真实直链 → 原样放行。
        // 少了这一句，会把 https 链接的 lastPathSegment 当歌曲 id 去查缓存，永远查不到。
        // file/content 是本地文件（智能离线缓存/本地音乐 SAF），同样原样放行，
        // 由 HeaderAwareDataSources 的 localFactory 打开。
        if (dataSpec.uri.scheme in PASSTHROUGH_SCHEMES) return dataSpec

        // yieyu://song/{source}/{id}：键带平台，跨平台同 id 不串链
        val segments = dataSpec.uri.pathSegments
        if (segments.size < 2) throw IOException("非法的媒体地址：${dataSpec.uri}")
        val source = segments[0]
        val songId = segments[1]
        val songKey = "$source|$songId"
        val entry = urlResolver.peek(UrlResolver.keyOf(songKey, qualityForKey(songKey)))
            ?: throw UrlNotReadyException(songKey)
        // 请求头仍然按解析后的 URL 注入（HeaderAwareDataSources 会查 UrlResolver.headersFor）
        return dataSpec.buildUpon().setUri(Uri.parse(entry.url)).build()
    }

    /**
     * warmUp 目标下标：认 Exo 当前/下一首与 state 当前三处候选
     * （判定见 [AutoAdvancePolicy.warmUpTargetIndex]）。自动推进瞬间
     * state 还停在上一首、Exo 已切到下一首，只认 state 会把自愈
     * 挡死在曲尾——这是「听完不自动下一首」的根因之一。
     */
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

    /** 缓存里没有 → 异步解析 → 重新 prepare（ExoPlayer 会重新走 DataSource.open） */
    private suspend fun warmUpThenPrepare(songKey: String, gen: Long) {
        warmUpKey = songKey
        if (isReleased || gen != queueGen) return
        val targetIndex = warmUpTargetIndex(songKey) ?: return
        val song = _state.value.queue.getOrNull(targetIndex)
            ?: songRegistry[songKey]
            ?: return
        // 目标就是正在播/正要播的这首才亮缓冲指示；只是下一首预热时
        // 别在当前曲上闪转圈
        if (targetIndex == exoPlayer.currentMediaItemIndex ||
            _state.value.currentSong?.let { keyOf(it) } == songKey
        ) {
            updateState { it.copy(isBuffering = it.playWhenReady, error = null) }
        }
        val outcome = resolveCatching(song, qualityFor(song))
        if (isReleased || gen != queueGen) return
        // 解析期间用户已切走（目标不再是当前/下一首）：成功不盲目
        // prepare，失败更不能拿当前歌去降档/跳歌
        val landedIndex = warmUpTargetIndex(songKey) ?: return
        val isExoCurrent = landedIndex == exoPlayer.currentMediaItemIndex
        logPlayback(
            "warmUp resolved=${outcome.cached != null} " +
                "exoState=${exoPlayer.playbackState} target=$landedIndex " +
                "exoCurrent=${exoPlayer.currentMediaItemIndex}",
        )
        val cached = outcome.cached
        if (cached == null) {
            // 解析失败已穷尽通道链：目标已是当前曲才收尾报错/跳歌；
            // 还只是下一首且当前曲还在播就先放着，轮到它时
            // transition+error 会再走 warmUp/recover，不能拿正在播
            // 的当前曲陪葬。但播放器已停（IDLE/ENDED）且还想播时，
            // 它的轮次已经到了、不会再有事件来叫醒谁——静默返回
            // 就是停在曲尾等用户手点，必须同样收尾跳歌/报错。
            val playerStoppedWantPlay =
                (exoPlayer.playbackState == Player.STATE_IDLE ||
                    exoPlayer.playbackState == Player.STATE_ENDED) &&
                    (desiredPlayWhenReady || exoPlayer.playWhenReady)
            if (isExoCurrent ||
                _state.value.currentSong?.let { keyOf(it) } == songKey ||
                playerStoppedWantPlay
            ) {
                syncStateToQueueIndex(landedIndex)
                recoverFromFailure(null, gen, resolveError = outcome.error ?: "解析失败")
            }
            return
        }
        if (isExoCurrent) {
            syncStateToQueueIndex(landedIndex)
            if (cached.url.startsWith("file:")) {
                // 联网失败的离线兜底：file: 不进直链缓存，懒解析 peek
                // 查不到，只 prepare 会 UrlNotReady→warmUp 打转。
                // 直接带地址重建当前曲落地。
                rebuildCurrent(resolvedUrl = cached.url)
            } else if (exoPlayer.playbackState == Player.STATE_ENDED) {
                // 已播完才解析回来：prepare 会搅乱结束态，走推进安全网
                handlePlaybackEnded()
            } else if (WarmUpPreparePolicy.shouldPrepare(exoPlayer.playbackState)) {
                // 非 IDLE 也 prepare（见 WarmUpPreparePolicy）：BUFFERING
                // 时不 prepare 会卡缓冲；READY/BUFFERING 下
                // 对已 prepared 的源是无操作，不打断正在播的流
                runCatching { exoPlayer.prepare() }
            }
            return
        }
        // 目标是下一首（还没轮到）：把它的懒解析地址换成真实直链，
        // Exo 预备下一源时不再撞 UrlNotReady，曲尾自然推进过去
        // （与无缝确保同一手法，只换下一首、不动正在播的当前曲）。
        if (landedIndex < exoPlayer.mediaItemCount) {
            exoPlayer.replaceMediaItem(
                landedIndex,
                toMediaItem(landedIndex, song, resolvedUrl = cached.url),
            )
        }
        // 播放器已经停下（上一首播完/出错停在 IDLE/ENDED）且还想播：
        // 光换地址不会自己走过去，直接推进到这首开播
        if ((exoPlayer.playbackState == Player.STATE_IDLE ||
                exoPlayer.playbackState == Player.STATE_ENDED) &&
            (desiredPlayWhenReady || exoPlayer.playWhenReady)
        ) {
            exoPlayer.seekTo(landedIndex, 0L)
            syncStateToQueueIndex(landedIndex)
            startPlayback()
            prefetchAhead()
        }
    }

    /**
     * transition 还没送达、state 还停在上一首时，把 state 对齐到
     * Exo 已切到的下标。state 已是这首时不动（曲中自愈不能把进度
     * 快照打回 0）。
     */
    private fun syncStateToQueueIndex(index: Int) {
        val snapshot = _state.value
        val song = snapshot.queue.getOrNull(index) ?: return
        if (snapshot.index == index &&
            snapshot.currentSong?.let { keyOf(it) } == keyOf(song)
        ) {
            return
        }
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

    /**
     * 播放失败自愈（旧版口径）：
     * 1. https 拉不动先回退原始 http 地址（[tryCleartextFallback]）；
     * 2. 清缓存后**逐档降音质** force 重解析（只影响这一首）；
     * 3. 降到底还不行 → 跳过这首；单曲循环/队列只有一首/暂停
     *    意图 → 只报错不跳不播。全队列连续失败达到队列长度就
     *    停下，不能 wrap 着无限跳歌。
     * 不做同音质重试、不套自愈总预算封顶；原平台穷尽后跨平台
     * 兜底一次（链路外侧，见 tryCrossSourceFallback）：
     * 慢但能回的解析等它回来（各通道自带单请求预算）。
     *
     * [resolveError] 非空 = 纯解析失败（通道链已穷尽）：直接收尾
     * 跳歌/报错，不再把解析整链重跑一遍。[failureMessage] 是流级
     * 失败的人读原因，仍走上面的降档自愈。
     * 明确无链（试听/无版权/404 类，见 DefinitiveResolveFailure）
     * 快速失败：降档再解析也还是无链，直接收尾，不白等。
     */
    private suspend fun recoverFromFailure(
        error: PlaybackException?,
        gen: Long,
        resolveError: String? = null,
        failureMessage: String? = null,
    ) {
        if (isReleased || gen != queueGen) return
        val song = _state.value.currentSong ?: return
        val songKey = keyOf(song)
        val message = failureMessage ?: error?.message ?: "播放失败"
        var lastResolveError: String? = resolveError

        // 失败前先看一眼缓存条目：清缓存之后就查不到了
        val failedEntry = urlResolver.peek(UrlResolver.keyOf(songKey, qualityFor(song)))
        val wasEncrypted = failedEntry?.encrypted == true

        if (tryCleartextFallback(song, songKey, failedEntry)) return

        if (resolveError == null) {
            when (val ladder = runResolveLadder(
                song, songKey, gen, wasEncrypted, lastResolveError,
            )) {
                RecoveryStep.Handled, RecoveryStep.Aborted -> return
                is RecoveryStep.Continue -> lastResolveError = ladder.lastResolveError
            }
        }
        if (isReleased || gen != queueGen) return
        if (_state.value.currentSong?.let { keyOf(it) } != songKey) return
        // 链路外侧兜底（2026-12-14 夜雨拍板）：原平台穷尽后自动
        // 跨平台匹配同曲，网关能解析回来就直接播。解析链路内部
        // 一根手指不碰，只调用它已有的跨平台能力；纯解析失败
        // （resolveError 非空）同样走到这里，不许跳过兜底直接收尾。
        if (tryCrossSourceFallback(song, songKey, gen)) return
        if (isReleased || gen != queueGen) return
        if (_state.value.currentSong?.let { keyOf(it) } != songKey) return
        finishRecoveryFailure(song, message, lastResolveError, wasEncrypted)
    }

    /**
     * 跨平台兜底：只兜底一次（[crossFallbackTried]），成功如实标注
     * actualSource/sourceSwitchNote，不冒充原平台。暂停意图下不
     * 擅自联网换源（冷启动恢复走自己的兜底判定）。
     */
    private suspend fun tryCrossSourceFallback(
        song: Song,
        songKey: String,
        gen: Long,
    ): Boolean {
        val wantPlay = desiredPlayWhenReady || exoPlayer.playWhenReady
        if (!wantPlay || !crossFallbackTried.add(songKey)) return false
        updateState { it.copy(isBuffering = true, error = null) }
        val cached = try {
            urlResolver.resolveViaCrossSource(song, qualityFor(song))
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: Throwable) {
            logPlaybackWarn(
                "cross fallback fail platform=${song.source.name} " +
                    "error=${e.javaClass.simpleName}: ${e.message}",
            )
            null
        } ?: return false
        if (isReleased || gen != queueGen) return true
        if (_state.value.currentSong?.let { keyOf(it) } != songKey) return true
        logPlayback(
            "cross fallback ok from=${song.source.name} " +
                "actual=${cached.actualSource?.name} note=${cached.sourceSwitchNote}",
        )
        updateState {
            it.copy(
                actualQuality = cached.actualQuality,
                actualSource = cached.actualSource,
                sourceSwitchNote = cached.sourceSwitchNote,
                error = null,
            )
        }
        val snapshot = _state.value
        val index = exoPlayer.currentMediaItemIndex
            .takeIf { it in snapshot.queue.indices } ?: snapshot.index
        if (index !in snapshot.queue.indices) return true
        rebuild(
            snapshot.queue,
            index,
            exoPlayer.currentPosition.coerceAtLeast(0L),
            playWhenReady = wantPlay,
            currentResolvedUrl = cached.url,
        )
        return true
    }

    /** 自愈每一步的去向（见 [recoverFromFailure] 说明） */
    private sealed interface RecoveryStep {
        data object Handled : RecoveryStep
        data object Aborted : RecoveryStep
        data class Continue(val lastResolveError: String?) : RecoveryStep
    }

    /**
     * https 直链拉不动：先回退 toHttps 前的 http 地址（不看明文开关），
     * 比降音质更对症。每首歌只试一次。true = 已回退重建，收工。
     */
    private fun tryCleartextFallback(
        song: Song,
        songKey: String,
        failedEntry: com.yieyu.core.player.playback.CachedUrl?,
    ): Boolean {
        val entry = failedEntry ?: return false
        val fallbackUrl = entry.fallbackUrl ?: return false
        if (fallbackUrl == entry.url) return false
        // https 拉不动就回退原始 http（旧版口径）：不看明文开关，
        // 开关只管网关接口请求，不许堵已取到的直链播放。
        if (!fallbackTried.add(songKey)) return false
        urlResolver.put(
            UrlResolver.keyOf(songKey, qualityFor(song)),
            entry.copy(url = fallbackUrl, fallbackUrl = null),
        )
        rebuildCurrent()
        return true
    }

    /**
     * 清缓存后逐档降音质 force 重解析；明确无链快速失败停梯子
     * （加密直链除外：降档真能拿到明文）。不做同音质重试、
     * 不自动换源、不套总预算——旧版自愈就这条梯子。
     */
    private suspend fun runResolveLadder(
        song: Song,
        songKey: String,
        gen: Long,
        wasEncrypted: Boolean,
        initialResolveError: String?,
    ): RecoveryStep {
        var lastResolveError = initialResolveError
        urlResolver.invalidate(songKey, qualityFor(song))
        while (!isReleased && gen == queueGen) {
            val next = degradeQuality(song) ?: break
            // 降档后的键也清掉：旧的该档直链可能同样已过期/播不动，
            // force 本就绕缓存读，这里清的是 DataSource peek 的旧条目
            urlResolver.invalidate(songKey, next)
            updateState { it.copy(isBuffering = it.playWhenReady, error = null) }
            val outcome = resolveCatching(song, next, force = true)
            lastResolveError = outcome.error ?: lastResolveError
            if (outcome.cached != null) {
                if (isReleased || gen != queueGen) return RecoveryStep.Aborted
                if (_state.value.currentSong?.let { keyOf(it) } != songKey) {
                    return RecoveryStep.Aborted
                }
                // 离线兜底 file: 不进直链缓存，地址直接带进重建
                rebuildCurrent(resolvedUrl = outcome.cached.url)
                return RecoveryStep.Handled
            }
            // 这一档暴露明确无链：剩余档位同样无链，停梯子直接收尾。
            // 加密直链例外——继续降档可能拿到明文。
            if (!wasEncrypted &&
                DefinitiveResolveFailure.isDefinitive(outcome.error)
            ) {
                logPlaybackWarn(
                    "recover definitive-no-link at degraded tier " +
                        "platform=${song.source.name} quality=${next.name}",
                )
                break
            }
        }
        return RecoveryStep.Continue(lastResolveError)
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
                "「${song.title}」拿到的是加密直链（服务端回了 ekey），当前版本还不支持解密。" +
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
        val canSkip = playbackSettings.options().autoSkipOnError &&
            snapshot.queue.size > 1 &&
            snapshot.playMode != PlayMode.SINGLE_LOOP &&
            // 暂停意图（冷启动恢复失败等）绝不自动跳歌开播
            exoPlayer.playWhenReady &&
            consecutiveFailures < snapshot.queue.size
        if (!canSkip) {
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
        // 自愈跳歌也要推进到底：Exo repeat 与界面模式分叉时队尾
        // seekToNext 是空操作，先按界面模式对齐、没下一首就绕回队首
        // （单曲循环已在 canSkip 排除，这里只剩列表循环/随机）
        applyPlayMode(snapshot.playMode)
        if (exoPlayer.hasNextMediaItem()) {
            exoPlayer.seekToNextMediaItem()
        } else {
            exoPlayer.seekTo(0, 0L)
        }
        // 首曲解析失败路径没 prepare 过（STATE_IDLE）：跳歌前先 prepare，
        // 否则 seek 完仍是 idle、永远不出声
        if (exoPlayer.playbackState == Player.STATE_IDLE) exoPlayer.prepare()
        startPlayback()
    }

    /** 按当前 Exo 下标/进度/意图重建队列（recover/切音质共用，不吃过期快照） */
    private fun rebuildCurrent(resolvedUrl: String? = null) {
        val snapshot = _state.value
        val index = exoPlayer.currentMediaItemIndex
        if (index !in snapshot.queue.indices) return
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
        if (isReleased || queue.isEmpty()) return
        val safeIndex = index.coerceIn(0, queue.lastIndex)
        queue.forEach { songRegistry[keyOf(it)] = it }
        exoPlayer.setMediaItems(
            queue.mapIndexed { i, song ->
                toMediaItem(
                    i, song,
                    resolvedUrl = if (i == safeIndex) currentResolvedUrl else null,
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

    /** 降一档音质，返回新的档位；已经到底返回 null（降档梯子见 [NEXT_QUALITY_TIER]） */
    private fun degradeQuality(song: Song): AudioQuality? {
        val next = NEXT_QUALITY_TIER[qualityFor(song)] ?: return null
        if (effectiveQuality.size >= REGISTRY_CAPACITY) effectiveQuality.clear()
        effectiveQuality[keyOf(song)] = next
        return next
    }

    /** 真实直链（http/https）判据：无缝确保/省流量换回懒解析共用，别各写一份 */
    private fun String?.isDirectStreamScheme(): Boolean = this in DIRECT_STREAM_SCHEMES

    private fun keyOf(song: Song): String = "${song.source.name}|${song.id}"

    private fun qualityFor(song: Song): AudioQuality = qualityForKey(keyOf(song))

    private fun qualityForKey(songKey: String): AudioQuality =
        effectiveQuality[songKey] ?: featureOptions.effectiveQuality(quality, meteredNetwork)

    private fun prefetchAhead() {
        val snapshot = _state.value
        if (snapshot.queue.isEmpty()) return
        // 限流根因修：不再预取后面 3 首（每首一整条降档梯子，
        // 当前曲还没播完网关先被打限流）。只保留用户开了无缝时
        // 解析真实下一首这 1 首，成功链进缓存、切歌直接命中。
        // 播客：书签/章节按新歌刷新；队列内切到本地集时续播到上次位置
        refreshPodcastStateForCurrent()
        resumePodcastIfNeeded(snapshot)
        if (featureOptions.gaplessEnabled) ensureGaplessNext()
    }

    /** 播客续播：单曲循环重播不续——那是明确要从头再听一遍 */
    private fun resumePodcastIfNeeded(snapshot: PlaybackState) {
        val currentSong = snapshot.currentSong ?: return
        if (snapshot.playMode == PlayMode.SINGLE_LOOP) return
        if (!featureOptions.podcastMode || !currentSong.isLocalFile()) return
        val resumeMs = PodcastLogic.resumePositionMs(podcastStore.entry(currentSong.id))
            ?: return
        if (exoPlayer.currentPosition >= resumeMs - 1_000L) return
        seekInternal(resumeMs, resetAnalysis = false)
        _positionMs.value = resumeMs
    }

    // ---------------------------------------------------------------- 播放功能运行时

    /**
     * 切歌钩子：A-B/响度测量/定时/淡入都在这里收口。
     * [reason] 是 Media3 的 transition reason（AUTO=自然播完推进，SEEK=手动切）。
     */
    private fun onTrackTransition(song: Song, reason: Int) {
        val key = keyOf(song)
        // A-B 属于上一首：自然推进/手动切都清；单曲循环 REPEAT 是同一首，保留
        if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT && abLoopKey != key) {
            clearAbLoopInternal()
        }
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
        if (!repeat) _waveform.value = WaveformState.EMPTY
        updateState {
            it.copy(
                loudnessMeasuredLufs = null,
                truePeakDbtp = null,
                losslessSummary = null,
            )
        }
        handleSleepAfterCurrentTransition(key, reason)
        startTransitionFade(reason)
        if (featureOptions.gaplessEnabled) ensureGaplessNext()
    }

    /**
     * BPM/调性切歌处置：换歌清累积，缓存命中直接供数并关累积（只留脉冲）；
     * 单曲循环同曲保留已测/缓存，不重测——缓存供数中什么都不动，
     * 非缓存供数的循环也不动（累积接着测同一首）。
     */
    private fun resetTempoKeyForTransition(key: String, reason: Int) {
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) return
        spectrumProcessor.resetTempoKey()
        val cached = tempoKeyCache.get(key)
        tempoKeyFromCacheKey = if (cached != null) key else null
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

    /**
     * 「播完本曲停」：自然推进到下一首说明时长未知没能在曲尾拦住，立刻停；
     * 手动切走说明用户改主意，定时作废不打扰。
     */
    private fun handleSleepAfterCurrentTransition(key: String, reason: Int) {
        if (!_state.value.sleepAfterCurrent) return
        // 单曲循环时长未知时曲尾窗口拦不住，REPEAT transition 就是
        // 「本曲播完」的证据：同曲也要停，否则无限循环永不睡
        if (sleepTargetKey == key &&
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
        ) {
            cancelSleepTimer()
            pause()
            return
        }
        if (sleepTargetKey == null || sleepTargetKey == key) return
        val wasAuto = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
        cancelSleepTimer()
        if (wasAuto) pause()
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

    /**
     * 单播放器淡入：音量包络 0->1。做不到真双播放器重叠混音
     * （两首歌同时响），这是曲尾淡出 + 曲首淡入的串行包络，界面文案如实说明。
     */
    private fun startFadeIn(durationMs: Int) {
        fadeInJob?.cancel()
        if (durationMs <= 0) {
            setEnvelopeVolume(1f)
            return
        }
        fadeInJob = scope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            while (isActive) {
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                setEnvelopeVolume(PlaybackFeatureMath.fadeInVolume(elapsed, durationMs))
                if (elapsed >= durationMs) break
                delay(FADE_TICK_MS)
            }
            if (isActive) setEnvelopeVolume(1f)
        }
    }

    /**
     * 无缝确保：下一首的 MediaItem 换成**真实直链**。
     *
     * 原先下一首是 yieyu:// 懒解析地址，ExoPlayer 预备下一源时要等
     * DataSource 查缓存；缓存命中其实也能无缝，但直链过期/预取失败时
     * 就会在切歌瞬间抛 UrlNotReady 走自愈，听感就是一顿。
     * 这里提前解析并 replaceMediaItem，ExoPlayer 能真正预缓冲下一源。
     * 解析延迟本身消不掉：预取窗口内没解析完，切歌仍可能顿——如实说明。
     */
    private fun ensureGaplessNext() {
        if (isReleased || queuePending) return
        val snapshot = _state.value
        val nextIndex = exoPlayer.nextMediaItemIndex
        if (nextIndex !in snapshot.queue.indices) return
        if (nextIndex >= exoPlayer.mediaItemCount) return
        // 单曲循环/单曲队列的「下一首」就是自己：解析它纯属浪费，
        // 曲尾 ticker 还会每 10 秒重打一次解析通道
        if (nextIndex == exoPlayer.currentMediaItemIndex) return
        val song = snapshot.queue[nextIndex]
        val key = keyOf(song)
        val item = exoPlayer.getMediaItemAt(nextIndex)
        if (item.localConfiguration?.uri?.scheme.isDirectStreamScheme()) return
        val now = SystemClock.elapsedRealtime()
        if (gaplessEnsuredKey == key && now - gaplessEnsuredAtMs < GAPLESS_RETRY_MS) return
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
        if (isReleased || gen != queueGen || queuePending) return
        val live = _state.value
        if (nextIndex !in live.queue.indices || keyOf(live.queue[nextIndex]) != key) return
        if (nextIndex >= exoPlayer.mediaItemCount) return
        if (nextIndex == exoPlayer.currentMediaItemIndex) return
        val liveItem = exoPlayer.getMediaItemAt(nextIndex)
        if (liveItem.localConfiguration?.uri?.scheme.isDirectStreamScheme()) return
        exoPlayer.replaceMediaItem(
            nextIndex,
            toMediaItem(nextIndex, song, resolvedUrl = resolved.url),
        )
    }

    /**
     * progressTicker 每 250ms 调：A-B/静音裁剪/定时曲尾/淡出/无缝/分析。
     *
     * 优先级（冲突时）：A-B 循环 > 定时「播完本曲停」> 静音尾部裁剪。
     * A-B 是用户正在用的循环区间，尾部裁剪不能把人从循环里拽走；
     * 定时停播是"这首完了就停"，尾部静音到达即视为这首完了——
     * 停在尾部静音起点而不是跳下一首（跳了就违背定时意图）；
     * 单曲循环下尾部裁剪跳回首部内容起点（或 0），不切歌。
     */
    private fun featureTicker(positionMs: Long, durationMs: Long) {
        val snapshot = _state.value
        val playing = exoPlayer.isPlaying
        recordPodcastProgressThrottled(snapshot, positionMs, durationMs, playing)
        val songKey = snapshot.currentSong?.let { keyOf(it) }
        if (tryAbLoop(snapshot, songKey, positionMs, playing)) return
        ensureWaveformTarget(songKey, positionMs, durationMs)
        if (playing && !bitPerfectActive && featureOptions.silenceTrimEnabled && songKey != null &&
            silenceTrimTicker(positionMs, durationMs, snapshot, songKey)
        ) {
            return
        }
        val remaining = if (durationMs > 0L) durationMs - positionMs else -1L
        // 定时「播完本曲停」：曲尾 400ms 内暂停，不等它推进到下一首
        if (playing && snapshot.sleepAfterCurrent && remaining in 0..SLEEP_END_WINDOW_MS &&
            sleepTargetKey == songKey
        ) {
            cancelSleepTimer()
            pause()
            return
        }
        // 淡出包络（淡入 job 在跑时不抢音量）
        val fadeMs = featureOptions.crossfadeMs
        if (fadeMs > 0 && playing && remaining >= 0L && fadeInJob?.isActive != true) {
            setEnvelopeVolume(PlaybackFeatureMath.fadeOutVolume(remaining, fadeMs))
        }
        // 无缝：曲尾 45s 内再确保一次下一首直链（防预取时直链已过期）
        if (featureOptions.gaplessEnabled && playing && remaining in 0..GAPLESS_NEAR_END_MS) {
            ensureGaplessNext()
        }
        analysisTicker(playing)
    }

    /** 播客进度节流落盘：播放中每 5 秒记一次，进程被杀最多丢 5 秒 */
    private fun recordPodcastProgressThrottled(
        snapshot: PlaybackState,
        positionMs: Long,
        durationMs: Long,
        playing: Boolean,
    ) {
        if (!playing || !featureOptions.podcastMode) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPodcastRecordMs < 5_000L) return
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
        val abB = snapshot.abLoopB ?: return false
        if (!playing || abLoopKey != songKey) return false
        if (positionMs < abB || positionMs > abB + AB_TRIGGER_WINDOW_MS) return false
        seekInternal(abA, resetAnalysis = false)
        _positionMs.value = abA
        return true
    }

    /**
     * 波形目标补设：切歌时时长未知（0），拿到真实时长后以当前位为锚建；
     * 之前播过的部分保持未知（不假装测过），之后渐进填充。
     */
    private fun ensureWaveformTarget(songKey: String?, positionMs: Long, durationMs: Long) {
        if (waveformTargetDurationMs > 0L || durationMs <= 0L || songKey == null) return
        waveformTargetDurationMs = durationMs
        spectrumProcessor.setWaveformTarget(durationMs, positionMs, reset = true)
    }

    /**
     * 首尾静音裁剪。返回 true = 本 tick 已执行跳跃/切歌，ticker 收工。
     * 首部：已知且位置还在静音里（距内容起点 >500ms）才跳，每曲一次——
     * 用户手动 seek 回开头不会被再次拽走。尾部：已知且位置到达尾部
     * 静音起点即行动；尾部未知（还没播到结尾附近测不出）不猜。
     * 注意尾部能被测到靠的是音频管线预读：解码喂入领先播放位置，
     * 尾部静音在真正播到之前就已进检测器（领先量随缓冲而定，真机验证）。
     */
    private fun silenceTrimTicker(
        positionMs: Long,
        durationMs: Long,
        snapshot: PlaybackState,
        songKey: String,
    ): Boolean {
        val trim = spectrumProcessor.silenceTrimMs() ?: return false
        val headEnd = trim.headEndMs
        if (headEnd != null && headEnd > 0L &&
            headTrimmedKey != songKey &&
            positionMs < headEnd - HEAD_TRIM_MARGIN_MS
        ) {
            headTrimmedKey = songKey
            seekInternal(headEnd, resetAnalysis = false)
            _positionMs.value = headEnd
            return true
        }
        val tailStart = trim.tailStartMs
        if (tailStart == null || durationMs <= 0L || tailStart >= durationMs ||
            positionMs < tailStart || tailTrimmedKey == songKey
        ) {
            return false
        }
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

    /**
     * 分析轮询（4Hz）：R128 快照驱动响度增益 + 实测值/假无损摘要进状态；
     * 波形 1Hz 且覆盖变化才发新快照。显示值量化到 0.1，状态不每 tick 变。
     */
    private fun analysisTicker(playing: Boolean) {
        analysisTick++
        spectrumProcessor.loudnessSnapshot()?.let { publishLoudness(it, playing) }
        if (playing && analysisTick % 2L == 0L) {
            chordTicker()
        }
        if (analysisTick % WAVEFORM_TICKS_PER_UPDATE == 0L) {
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
        val gainShown = if (featureOptions.loudnessEnabled) {
            kotlin.math.round(loudnessGainDbCurrent * 10f) / 10f
        } else {
            null
        }
        val summary = spectrumProcessor.losslessReport().summary
        val current = _state.value
        val unchanged = current.loudnessMeasuredLufs == measuredShown &&
            current.truePeakDbtp == peakShown &&
            current.loudnessGainDb == gainShown &&
            current.losslessSummary == summary
        if (unchanged) return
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
        if (!featureOptions.loudnessEnabled || !playing) return
        val next = PlaybackFeatureMath.loudnessDecisionDb(
            currentDb = loudnessGainDbCurrent,
            integratedLufs = loudness.integratedLufs,
            shortTermLufs = loudness.shortTermLufs,
            truePeakDbtp = loudness.truePeakDbtp,
            targetLufs = featureOptions.loudnessTargetDb,
            elapsedSeconds = loudness.durationSeconds,
            dtSeconds = PROGRESS_INTERVAL_MS / 1000f,
        ) ?: return
        if (kotlin.math.abs(next - loudnessGainDbCurrent) <= 0.001f) return
        loudnessGainDbCurrent = next
        applyGainChain()
    }

    /** 显示值量化到 0.1：状态不每 tick 变 */
    private fun Double.quantizedShown(): Float =
        (kotlin.math.round(this * 10) / 10.0).toFloat()

    /** 波形快照覆盖变化才发，免得叶子无谓重组 */
    private fun publishWaveformIfChanged() {
        val snap = spectrumProcessor.waveformSnapshot() ?: return
        if (kotlin.math.abs(snap.coverage - _waveform.value.coverage) <= 0.0005f) return
        _waveform.value = WaveformState(snap.peaks, snap.coverage)
    }

    /**
     * 和弦轮询（2Hz）：短时色度 → 模板估计 → 平滑后进状态。
     * 与 BPM/调性不同：缓存命中关累积时短时色度仍更新，和弦照常；
     * 判不了就如实 null（未识别），摘要没变不发新状态。
     */
    private fun chordTicker() {
        if (_state.value.currentSong == null) return
        val chroma = spectrumProcessor.chromaSnapshot()
        val estimate = chroma?.let {
            com.yieyu.core.domain.util.ChordDetection.estimate(it)
        }
        val shown = chordTracker.update(estimate)
        val current = _state.value
        if (current.chordLabel != shown?.label ||
            current.chordSummary != shown?.summary
        ) {
            updateState {
                it.copy(
                    chordLabel = shown?.label,
                    chordSummary = shown?.summary,
                )
            }
        }
    }

    /**
     * BPM/调性轮询（1Hz，与波形同节拍）：缓存供数时跳过（不重复算）；
     * 否则取内核快照进状态，够可信就落缓存（下次播直接命中）。
     * 摘要没变不发新状态，避免整页重组。
     */
    private fun tempoKeyTicker() {
        val song = _state.value.currentSong ?: return
        val key = keyOf(song)
        if (tempoKeyFromCacheKey == key) return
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
        if (current.currentSong?.let { keyOf(it) } != key) return
        if (current.tempoSummary != snap.bpmSummary ||
            current.keySummary != snap.keySummary ||
            current.audioFeatures != features
        ) {
            updateState {
                it.copy(
                    audioFeatures = features,
                    tempoSummary = snap.bpmSummary,
                    keySummary = snap.keySummary,
                )
            }
        }
        if (tempoKeyCache.put(key, features)) {
            scope.launch { tempoKeyCache.persist() }
        }
    }

    // ---------------------------------------------------------------- 持久化

    private fun persist() {
        val snapshot = _state.value
        if (snapshot.queue.isEmpty() || isReleased) return

        val position = if (queuePending || exoPlayer.playbackState == Player.STATE_IDLE) {
            snapshot.positionMs
        } else {
            exoPlayer.currentPosition.coerceAtLeast(0L)
        }
        val toSave = PlaybackSnapshot(
            queue = snapshot.queue,
            index = snapshot.index.coerceIn(0, snapshot.queue.lastIndex),
            positionMs = position,
            playMode = snapshot.playMode,
            quality = snapshot.quality,
            gain = if (snapshot.gain.isFinite()) snapshot.gain else 1f,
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
            if (persistRunning) return
            persistRunning = true
        }
        scope.launch { drainPersistQueue() }
    }

    /** 串行消费落盘队列：取走待办与关运行标记同锁，后到的操作覆盖先到的 */
    private suspend fun drainPersistQueue() {
        while (true) {
            val next = synchronized(this) {
                val value = pendingPersist
                pendingPersist = null
                if (value == null) persistRunning = false
                value
            } ?: break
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
                if (op.progressOnly) {
                    store.saveProgress(op.snapshot)
                } else {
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
        if (isReleased || snapshot.queue.isEmpty() || userTouched || gen != queueGen) return
        if (_state.value.queue.isNotEmpty()) return

        quality = snapshot.quality
        // 主增益以音效偏好为准；偏好里没存过（老版本升级）才从快照迁移。
        // 必须 clamp：持久化里若残留 0（历史上允许过，或被别处写脏），
        // 增益器会把每个样本乘成 0 → 完全静音但进度照走。NaN 同理。
        val safeGain = if (effectOptions.masterGain != null) {
            masterGain
        } else {
            (if (snapshot.gain.isFinite()) snapshot.gain else 1f).coerceIn(
                SpectrumAudioProcessor.MIN_GAIN,
                SpectrumAudioProcessor.MAX_GAIN,
            ).also { migrated ->
                persistEffectOptions { it.copy(masterGain = migrated) }
            }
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

        val outcome = resolveCatching(current, qualityFor(current))
        // 冷启动原平台解析失败同样走跨平台兜底（只一次），
        // 兜底回来再判定自动播放，不许失败直接 return 把
        // 「开了启动自动播放」吞掉
        val resolved = outcome.cached ?: run {
            crossFallbackTried.add(keyOf(current))
            try {
                urlResolver.resolveViaCrossSource(current, qualityFor(current))
            } catch (e: CancellationException) {
                throw e
            } catch (e: VirtualMachineError) {
                throw e
            } catch (e: Throwable) {
                logPlaybackWarn(
                    "restore cross fallback fail platform=${current.source.name} " +
                        "error=${e.javaClass.simpleName}: ${e.message}",
                )
                null
            }
        }
        if (isReleased || userTouched || gen != queueGen) return
        exoPlayer.setMediaItems(
            snapshot.queue.mapIndexed { i, song ->
                toMediaItem(
                    i, song,
                    // 离线兜底 file: 不进直链缓存，地址直接带上，
                    // 否则 prepare 后懒解析 peek 未命中打转
                    resolvedUrl = if (i == index) resolved?.url else null,
                )
            },
            index,
            position,
        )
        if (resolved == null) {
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
        if (autoPlay) serviceStarter.ensureStarted(foreground = true)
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

    /**
     * [resolvedUrl] 非空时用真实直链；否则用 `yieyu://song/{source}/{id}` 伪协议交给
     * ResolvingDataSource 懒解析。mediaId 带队列下标：同一首歌出现两次也能分清是哪一份。
     */
    private fun toMediaItem(index: Int, song: Song, resolvedUrl: String? = null): MediaItem {
        val current = _state.value.index
        val queueSize = _state.value.queue.size
        // 会话元数据一次喂全：Android 13+ 媒体面板/锁屏/蓝牙只认 MediaSession
        // 报的这一份，缺 displayTitle/subtitle/durationMs 就会出现
        // "面板里没歌手/没时长/标题空白"，而 App 内一切正常。
        // 与 MediaLibraryTree.songMetadata 同口径，两处别再漂移。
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
        // 封面走文件管道不走 Binder 字节：命中缓存时 artworkUri 已是缓存
        // 原图的 content URI（见 artworkUriFor），通知/锁屏/系统面板按 URI
        // 读全尺寸原图，UI 仍用 song.coverUrl 原图，处处不降质。
        // 内嵌 artworkData 只作兜底：content URI 拼不出来（FileProvider
        // 未配置等）且正是当前曲时，才嵌封顶 256KB 的字节——MediaItem 会经
        // MediaSession 的 Binder 广播，事务缓冲约 1MB 全进程共享。
        // 只嵌当前曲：会话广播的是当前 metadata，下一首的字节没人读，
        // 此前当前+后两首各 256KB 合计 768KB，再叠上岛歌词 JSON 与
        // 队列 timeline 就贴着 1MB 上限，TransactionTooLarge 让
        // controller 反复断开与播放打架。下一首走 URI 管道预热。
        if (index == current.coerceAtLeast(0) && artworkUri?.scheme != "content") {
            artworkCache.peek(song.coverUrl, MAX_EMBEDDED_ARTWORK_BYTES)?.let { bytes ->
                metadata.setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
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

    /**
     * 预取封面：只补"还没图、且不是当前正在播放"的那几首。
     *
     * 为什么不动当前这首：换 MediaItem 会重新准备播放源，为了封面去换一版
     * 换来的是切歌瞬间的毛刺——这个项目已经为"没有毛刺"付过太多学费。
     * 当前这首等下次被重建（重启/重新入队）时自然就有图了。
     */
    private fun warmArtwork() {
        val current = exoPlayer.currentMediaItemIndex
        val count = exoPlayer.mediaItemCount
        if (current < 0 || count <= 0) return
        // 队尾自动推进绕回队首：预热窗口同样绕回，否则绕回那首
        // 封面没落盘、切过去通知先空一帧（与 toMediaItem 同口径）
        val indices = (0..ARTWORK_AHEAD).map { (current + it) % count }.distinct()
        for (index in indices) {
            val item = exoPlayer.getMediaItemAt(index)
            val url = item.mediaMetadata.artworkUri?.toString() ?: continue
            if (!url.startsWith("http")) continue // 已是文件 content URI，管道已通
            if (artworkCache.peekFile(url) != null) continue
            if (!artworkInFlight.add(url)) continue
            val gen = queueGen
            scope.launch { fetchArtworkAsync(index, item, url, gen) }
        }
    }

    /**
     * 封面字节回来后只在它还没成为当前曲时替换，避免打断正在播放的那首；
     * 下标/身份/已有图逐道核对，队列变了就丢弃。
     */
    private suspend fun fetchArtworkAsync(index: Int, item: MediaItem, url: String, gen: Long) {
        try {
            val file = artworkCache.ensureFile(url, artworkSource) ?: return
            if (isReleased || gen != queueGen) return
            if (index == exoPlayer.currentMediaItemIndex) return
            if (index >= exoPlayer.mediaItemCount) return
            val live = exoPlayer.getMediaItemAt(index)
            if (live.mediaId != item.mediaId) return
            if (live.mediaMetadata.artworkUri?.scheme == "content") return
            // 原图落盘后把 artworkUri 换成文件 content URI：字节不进
            // MediaItem/Binder，显示方按 URI 读全尺寸原图。旧内嵌
            // artworkData 必须一并摘掉，buildUpon 默认保留它，
            // 不摘等于文件管道通了字节还在 Binder 里白占 256KB。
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

    /**
     * 封面 URI 管道：缓存命中给原图文件的 content URI（FileProvider，
     * 并授权系统界面读，锁屏/媒体面板才能打开）；没命中先给远程原图
     * URL，预取落盘后再换文件 URI。两种都不经 Binder 传字节、不降质。
     */
    private fun artworkUriFor(coverUrl: String?): Uri? {
        val url = coverUrl?.takeIf { it.isNotBlank() } ?: return null
        if (!url.startsWith("http")) return Uri.parse(url) // 本地封面本就是 file URI
        artworkCache.peekFile(url)?.let { file -> artworkFileUri(file)?.let { return it } }
        return Uri.parse(url)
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
        while (currentCoroutineContext().isActive) {
            tickProgress()
            nextTickAt += PROGRESS_INTERVAL_MS
            val waitMs = nextTickAt - SystemClock.elapsedRealtime()
            if (waitMs > 0L) {
                delay(waitMs)
            } else {
                // 已落后（主线程卡顿）：重新对齐，不连发补 tick
                nextTickAt = SystemClock.elapsedRealtime()
            }
        }
    }

    private fun tickProgress() {
        if (isReleased || queuePending || exoPlayer.mediaItemCount <= 0) return
        val position = exoPlayer.currentPosition.coerceAtLeast(0L)
        val duration = exoPlayer.duration.takeIf { d -> d > 0L } ?: _state.value.durationMs
        // 逐 tick 只写独立进度流：收集 state 的整页不再跟着进度重组。
        // 暂停态也同步（通知栏 seek 后 UI 不能停在旧位置）。
        if (_positionMs.value != position) {
            _positionMs.value = position
        }
        // duration 是事件级数据（拿到真实时长才变），变了才进 state；
        // 顺带把事件级 positionMs 快照刷新到当前值，避免快照长期过期。
        if (_state.value.durationMs != duration) {
            updateState { it.copy(positionMs = position, durationMs = duration) }
        }
        featureTicker(position, duration)
        stuckAtEndTicker()
        persistProgressIfDue()
    }

    /**
     * 曲尾卡死安全网（判定见 [AutoAdvancePolicy.stuckAtEndAction]）：
     * 不发 ENDED/transition 的停法（拖到正好曲尾停 READY、下一首
     * 懒解析错误被预加载吞掉停 BUFFERING）靠这里发现并推进，
     * 与 ENDED 安全网共用 [handlePlaybackEnded] 的去向执行。
     * 只动队列推进：seek + 意图下发，不碰解析/拉流。
     */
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
            // 不是卡死或宽限未到：候选条件一断，计时必须清零重来，
            // 否则曲中多次短暂停顿会攒够宽限误推进。用位置/播放态
            // 复核候选是否还成立，成立才保留计时等宽限。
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
                if (!stillCandidate) stuckAtEndIdentity = null
            }
            AutoAdvancePolicy.EndedAction.Stop -> {
                stuckAtEndIdentity = null
                // 「播完本曲停」贴尾卡死：featureTicker 的曲尾暂停
                // 只在 playing 时触发，这里补上停的动作
                if (sleepStopDue) {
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
        if (!exoPlayer.isPlaying && exoPlayer.playbackState != Player.STATE_BUFFERING) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPersistMs < PERSIST_INTERVAL_MS) return
        lastPersistMs = now
        persist()
    }

    private fun updateState(block: (PlaybackState) -> PlaybackState) {
        if (isReleased) return
        val before = _state.value.positionMs
        _state.update(block)
        // 事件级 positionMs 变了（seek/切歌/重播）就同步独立流，叶子立刻跟上；
        // 没变的 update 不碰流，避免拿过期快照把 tick 进度打回去
        val after = _state.value.positionMs
        if (after != before) {
            _positionMs.value = after
        }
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

        /** 失败降档梯子：不在表里（STANDARD）即已到底 */
        val NEXT_QUALITY_TIER = mapOf(
            AudioQuality.MASTER to AudioQuality.FLAC_24BIT,
            AudioQuality.FLAC_24BIT to AudioQuality.FLAC,
            AudioQuality.FLAC to AudioQuality.HIGH,
            AudioQuality.HIGH to AudioQuality.STANDARD,
        )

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
