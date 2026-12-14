package com.yieyu.core.player

import java.io.IOException

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.EncryptionInfo
import com.yieyu.core.domain.model.SongAudioFeatures
import com.yieyu.core.domain.model.MonoMode
import com.yieyu.core.domain.model.PodcastBookmark
import com.yieyu.core.domain.model.PodcastChapter
import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.domain.repository.CarLyricMode
import com.yieyu.core.domain.repository.FailurePolicy
import com.yieyu.core.domain.repository.ResolveAttempt
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.player.audio.BitPerfectState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** 播放模式 */
enum class PlayMode {
    LIST_LOOP,
    SINGLE_LOOP,
    SHUFFLE;

    fun next(): PlayMode = when (this) {
        LIST_LOOP -> SINGLE_LOOP
        SINGLE_LOOP -> SHUFFLE
        SHUFFLE -> LIST_LOOP
    }

    val label: String
        get() = when (this) {
            LIST_LOOP -> "列表循环"
            SINGLE_LOOP -> "单曲循环"
            SHUFFLE -> "随机播放"
        }
}

/** 播放器对外唯一状态出口，UI 只订阅它 */
data class PlaybackState(
    val currentSong: Song? = null,
    val queue: List<Song> = emptyList(),
    val index: Int = -1,
    val isPlaying: Boolean = false,
    /** 用户意图：想不想播。缓冲/焦点暂停时 isPlaying=false 但这里仍为 true，toggle/图标以它为准 */
    val playWhenReady: Boolean = false,
    val isBuffering: Boolean = false,
    val isCompleted: Boolean = false,
    /**
     * 事件级进度快照（seek/切歌/暂停等事件时更新），**逐 tick 不再写这里**——
     * 否则整页 UI 跟着进度重组。逐 tick 进度走 [MusicPlayer.positionMs] 独立流，
     * 需要平滑进度的叶子节点（进度条/歌词/MiniPlayer 进度线）单独收集它。
     */
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playMode: PlayMode = PlayMode.LIST_LOOP,
    val quality: AudioQuality = AudioQuality.HIGH,
    /** 解析服务回报的实际音质（可能低于请求档）；null = 还没解析出当前曲 */
    val actualQuality: AudioQuality? = null,
    /**
     * 当前曲**实际在播的来源平台**；null = 还没解析出。
     * 与 [Song.source] 不同时说明发生了跨平台换源（原平台失败/无直连），
     * 界面必须如实标注，不许冒充原平台。原因见 [sourceSwitchNote]。
     */
    val actualSource: com.yieyu.core.domain.repository.MusicPlatform? = null,
    /** 换源说明（如「QQ音乐播放失败，已换源：酷我音乐」）；没换源为 null */
    val sourceSwitchNote: String? = null,
    /** 音质切换中（新档位解析/重建未落地）；界面据此显示切换指示、禁用连点 */
    val isQualitySwitching: Boolean = false,
    val gain: Float = 1f,
    val error: String? = null,
    /** 倍速（保调）：0.5-2.0 */
    val speed: Float = 1f,
    /** 变调（半音）：-6..+6 */
    val pitchSemitones: Int = 0,
    /** 高质量变速/变调（相位声码器；关 = Media3 Sonic） */
    val hqStretch: Boolean = false,
    /** 切歌淡入淡出时长 ms：0 = 关 */
    val crossfadeMs: Int = 0,
    /** 无缝播放开关（默认关：不预解析下一首，用户开了才预解析） */
    val gaplessEnabled: Boolean = false,
    /** 响度均衡开关与目标（Integrated LUFS，-20..-12） */
    val loudnessEnabled: Boolean = false,
    val loudnessTargetDb: Float = -16f,
    /** 响度均衡当前实际施加的增益 dB（关/还没测出来 = null，界面如实显示） */
    val loudnessGainDb: Float? = null,
    /** 人声：0=原唱 1=伴奏 2=人声增强；强度 0..1 */
    val vocalMode: Int = 0,
    val vocalStrength: Float = 0.8f,
    /** 四段压缩：开关 / 预设（0 平坦 1 低音 2 人声 3 空气 4 自定义） */
    val multibandEnabled: Boolean = false,
    val multibandPreset: Int = 0,
    /** 每段增益/阈值/压缩比（低/中低/中高/高，恒 4 个）与激励量 0..1 */
    val multibandGainDb: List<Float> = List(4) { 0f },
    val multibandThresholdDb: List<Float> = List(4) { 0f },
    val multibandRatio: List<Float> = List(4) { 1f },
    val multibandExciter: Float = 0f,
    /** 耳机校正 EQ：开关 / 型号 id / 强度 0..1 */
    val headphoneEqEnabled: Boolean = false,
    val headphoneProfile: Int = 0,
    val headphoneStrength: Float = 1f,
    /** Crossfeed 串音强度 0..1（0 = 关） */
    val crossfeedStrength: Float = 0f,
    /** 8D 旋转：开关 / 速度 Hz / 强度 */
    val orbit8dEnabled: Boolean = false,
    val orbit8dSpeedHz: Float = 0.08f,
    val orbit8dStrength: Float = 0.8f,
    /** 空间声场手动定位：开关 + 声源位置（x 左右 -1..1，y 前后 -1..1） */
    val spatialEnabled: Boolean = false,
    val spatialX: Float = 0f,
    val spatialY: Float = 0f,
    /**
     * 头部追踪空间音频：传感器真的在跑才 true；[headTrackingAvailable]
     * = 设备有 rotation vector 传感器（没有时界面如实标注不可用）；
     * [headTrackingPendingRestore] = 上次开着、重启未自动开（同 HRTF 取舍）。
     * 实时偏航走 [MusicPlayer.headYawDegrees] 独立流，不进这里防整页重组。
     */
    val headTrackingEnabled: Boolean = false,
    val headTrackingAvailable: Boolean = false,
    val headTrackingPendingRestore: Boolean = false,
    val headTrackingSensitivity: Float = 1f,
    /** 个人 HRTF（参数化近似）：开关 / A-B（true 个人档案）/ 头围耳高耳宽 */
    val personalHrtfEnabled: Boolean = false,
    val personalHrtfAbPersonal: Boolean = true,
    val personalHrtfHeadCircumferenceCm: Float = 57f,
    val personalHrtfEarHeightMm: Float = 65f,
    val personalHrtfEarWidthMm: Float = 32f,
    /** 修复：去削波开关+强度、降噪开关+强度（链首，延迟约 46ms） */
    val declipEnabled: Boolean = false,
    val declipStrength: Float = 0.7f,
    val denoiseEnabled: Boolean = false,
    val denoiseStrength: Float = 0.5f,
    /** 当前曲实测响度 LUFS（Integrated，前 3s 为 Short-term；null = 还没测出） */
    val loudnessMeasuredLufs: Float? = null,
    /** 当前曲真峰值 dBTP（null = 还没测出） */
    val truePeakDbtp: Float? = null,
    /** 假无损判定摘要（如「大概率真无损 · 截止 20.2kHz · 置信 100」；
     *  未知时含已分析秒数；null = 还没开始分析） */
    val losslessSummary: String? = null,
    /** 当前曲 BPM/调性/能量（本地分析或缓存；null = 还没开始分析，
     *  字段内未知为 null 如实显示。给配速/情绪歌单打底） */
    val audioFeatures: SongAudioFeatures? = null,
    /** BPM 摘要（如「128 BPM · 置信 82%」/「分析中 · 已分析 6s」） */
    val tempoSummary: String? = null,
    /** 调性摘要（如「C 大调 · 置信 76%」） */
    val keySummary: String? = null,
    /** 当前和弦标签（如「Am」）；null = 未识别（静音/判不了，如实显示） */
    val chordLabel: String? = null,
    /** 当前和弦摘要（如「Am 小三 · 置信 72%」）；null = 未识别 */
    val chordSummary: String? = null,
    /** 听力保护输出上限开关与上限 dB（相对满幅，-24..0） */
    val hearingCapEnabled: Boolean = false,
    val hearingCapDb: Float = -6f,
    /** 首尾静音裁剪开关 */
    val silenceTrimEnabled: Boolean = false,
    /** 定时关闭剩余 ms；null = 没设定时 */
    val sleepRemainingMs: Long? = null,
    /** 定时模式：播完当前曲停（与 sleepRemainingMs 互斥） */
    val sleepAfterCurrent: Boolean = false,
    /** A-B 循环点（当前曲内 ms）；切歌自动清 */
    val abLoopA: Long? = null,
    val abLoopB: Long? = null,
    /** HRTF 当前真的开着（传感器已启动） */
    val hrtfEnabled: Boolean = false,
    /**
     * 上次关 App 时 HRTF 是开着的，但重启**不自动恢复**（传感器耗电 +
     * 没戴耳机时双耳渲染反而怪），界面据此提示用户手动打开。
     */
    val hrtfPendingRestore: Boolean = false,
    /** 蓝牙 / 车载歌词策略（关 / 歌词作标题 / 歌词作副标题） */
    val carLyricMode: CarLyricMode = CarLyricMode.OFF,
    /** 省流量开关与计费网络音质上限 */
    val dataSaverEnabled: Boolean = false,
    val dataSaverQuality: AudioQuality = AudioQuality.STANDARD,
    /** 当前默认网络是否计费（移动数据 / 计费热点）；无网络时 false */
    val meteredNetwork: Boolean = false,
    /** 左右平衡 -1..1（-1 全左 +1 全右）与单耳混音模式 */
    val channelBalance: Float = 0f,
    val monoMode: MonoMode = MonoMode.OFF,
    /** 播客/有声书模式与跳过静音（跳静音只在播客模式下生效） */
    val podcastMode: Boolean = false,
    val podcastSkipSilence: Boolean = true,
    /** 动态范围扩展：开关 / 模式（0 向下 1 向上）/ 阈值 dB / 比率 / attack / release */
    val expanderEnabled: Boolean = false,
    val expanderMode: Int = 0,
    val expanderThresholdDb: Float = -24f,
    val expanderRatio: Float = 2f,
    val expanderAttackMs: Float = 5f,
    val expanderReleaseMs: Float = 150f,
    /** 房间声学修正：开关 / 档案名 / 强度（曲线本身在音效偏好里） */
    val roomEqEnabled: Boolean = false,
    val roomEqProfileName: String? = null,
    val roomEqStrength: Float = 1f,
    /**
     * 卷积 IR 来源：0 内置房间 1 合成场馆 2 用户导入；
     * [irLabel] 是合成/导入时的显示名（内置时为 null，用房间名）。
     */
    val irSourceKind: Int = 0,
    val irLabel: String? = null,
    /** 当前曲书签（播客模式 + 本地/已下载内容才有；按位置排序） */
    val podcastBookmarks: List<PodcastBookmark> = emptyList(),
    /** 当前曲章节（内嵌 ID3 + 手动合并；空 = 没有章节，如实显示） */
    val podcastChapters: List<PodcastChapter> = emptyList(),
    /** USB DAC 直通/DoP 状态（设备、实测输出格式、能力边界文案，见 BitPerfectLogic） */
    val bitPerfect: BitPerfectState = BitPerfectState(),
) {
    /** 省流量正在封顶：之后解析的歌按 [dataSaverQuality] 上限走（当前曲不打断） */
    val dataSaverActive: Boolean
        get() = dataSaverEnabled && meteredNetwork &&
            dataSaverQuality.ordinal < quality.ordinal

    /** 之后解析实际用的档位（省流量封顶后）；[quality] 仍是用户选的档位 */
    val effectiveQuality: AudioQuality
        get() = if (dataSaverActive) dataSaverQuality else quality

    // 列表循环/随机是 REPEAT_MODE_ALL，末尾能绕回第一首，按钮不能在末尾禁用
    val hasNext: Boolean
        get() = queue.size > 1 && index in queue.indices &&
            (index < queue.lastIndex || playMode != PlayMode.SINGLE_LOOP)
    val hasPrevious: Boolean
        get() = queue.size > 1 && index in queue.indices &&
            (index > 0 || playMode != PlayMode.SINGLE_LOOP)
    val progress: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
}

/** 网络地址解析：由数据层实现，播放器本身不碰网络细节 */
/** 解析结果：直链 + 该直链需要的请求头（防 403）+ 过期时间（解析服务给的 _cacheTTL / expi） */
data class ResolvedSource(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val expiresAtMs: Long? = null,
    /**
     * 解析服务回了非空 ekey —— 这条直链**可能**是加密的。
     *
     * 播放器不会因此拒绝播放（那正是以前"放不了歌"的原因之一）：
     * 先照常试着播，只有在真失败时才把"可能需要解密"作为失败原因告诉用户。
     */
    val encrypted: Boolean = false,
    /** toHttps 前的 http 地址：https 失败且用户允许明文时回退 */
    val fallbackUrl: String? = null,
    /** 解析服务回报的实际音质 */
    val actualQuality: AudioQuality? = null,
    /**
     * 同一音频流的备用 CDN 直链（如哔哩 dash 的 backup_url 列表首项）：
     * 与 [url] 同内容、同请求头口径，主链 open/read 失败（403 等）时
     * DataSource 层自动切它，不必整首重解析。与 [fallbackUrl] 不同：
     * 那是明文降级（要用户允许），这是同协议备用节点（直接切）。
     * 约定：network 侧 ResolvedPlay.backupUrl → app 组装层原样透传到这里；
     * 没有备用链就 null，不要拿 fallbackUrl 充数。
     */
    val backupUrl: String? = null,
    /**
     * 出链的尝试身份（通道 × 请求档，见 AttemptPlan）：流级失败时
     * 播放器据此续走计划剩余部分，已走过的尝试不重打。为 null
     * （本地文件/离线缓存/跨平台候选/替身）表示这条链不属于原曲
     * 计划：流失败直接收尾判定，不整计划重走同一条坏链。
     */
    val attempt: ResolveAttempt? = null,
    /**
     * 加密信息（scheme + ekey 值）透传：只内存进直链缓存，不落盘
     * 不进日志；有它必有 [encrypted]=true。本版不解密，播放口径
     * 不变（先试播，失败文案说明可能需解密）。
     */
    val encryption: EncryptionInfo? = null,
) {
    init {
        require(encryption == null || encrypted) {
            "有 EncryptionInfo 时 encrypted 必须为 true"
        }
    }
}

/**
 * 缓存里还没有这首歌的直链时抛出。
 *
 * 用异常而不是「在 DataSource 里 runBlocking 去解析」，是因为 ExoPlayer 的 Loader 线程被阻塞后
 * 切歌/seek 都无法中断，错误也会被压成一个笼统的 IOException。
 * 现在由 [com.yieyu.core.player.ExoMusicPlayer] 捕获它，异步解析完再 prepare 重试。
 */
class UrlNotReadyException(val songId: String) : IOException("播放地址未就绪：$songId")

fun interface PlayUrlProvider {
    suspend fun resolve(song: Song, quality: AudioQuality): ResolvedSource

    /** 当前失败三步策略（组装层读设置覆写；替身默认全开默认序） */
    fun failurePolicy(): FailurePolicy = FailurePolicy.DEFAULT

    /**
     * 一维计划解析：(通道 × 音质) 计划一次走完（见 AttemptPlan）。
     * [resumeAfter] 非空 = 流级失败续走，只走该尝试之后的剩余计划。
     * 默认实现退化为单次 [resolve]（替身/简单来源），组装层覆写真计划。
     */
    suspend fun resolvePlan(
        song: Song,
        quality: AudioQuality,
        resumeAfter: ResolveAttempt?,
    ): ResolvedSource = resolve(song, quality)

    /**
     * 基础尝试解析（预取专用）：只走首选通道 × 请求档一次，
     * 不展开失败步、不走跨平台尾部——预取是优化动作，
     * 不能把一次预取放大成整条计划的请求量。组装层覆写；
     * 默认退化为单次 [resolve]（替身/简单来源）。
     */
    suspend fun resolveBasic(
        song: Song,
        quality: AudioQuality,
    ): ResolvedSource = resolve(song, quality)
}

/**
 * 波形峰值快照（独立流，仿 positionMs：塞进 PlaybackState 会让整页
 * 跟着 1Hz 波形更新重组）。[peaks] 每桶 0..1，-1 = 未知（没播到，
 * 界面画占位细线，不假装静音）；空数组 = 无波形，进度条回退细轨。
 */
class WaveformState(
    val peaks: FloatArray = FloatArray(0),
    val coverage: Float = 0f,
) {
    companion object {
        val EMPTY = WaveformState()
    }
}

/** 只负责播放网络 URL 流的抽象 */
interface MusicPlayer {
    val state: StateFlow<PlaybackState>

    /**
     * 独立进度流（逐 tick 更新，约 250ms 一帧）。
     *
     * 与 [state] 分开的原因：进度是最热的数据，塞进 PlaybackState 会让所有
     * 收集 state 的页面整页重组。只有进度条/歌词/MiniPlayer 进度线这类叶子
     * 节点收集它；[PlaybackState.positionMs] 只保留事件级快照。
     *
     * 默认给共享的恒 0 流，保证旧 fake/替身实现不补这个成员也能编译。
     */
    val positionMs: StateFlow<Long>
        get() = EMPTY_POSITION_MS

    /** 波形峰值独立流（约 1Hz、覆盖变化才更新）；默认恒空流给 fake 用 */
    val waveform: StateFlow<WaveformState>
        get() = EMPTY_WAVEFORM

    /** 频谱（0..1 归一化），由 JNI/C++ 抽头实时产出 */
    val spectrum: StateFlow<FloatArray>

    /** 节拍脉冲 0..1（onset 驱动、随频谱 20fps 节拍更新）；默认恒 0 给 fake 用 */
    val beatPulse: StateFlow<Float>
        get() = EMPTY_BEAT_PULSE

    /**
     * 头部追踪实时偏航（度，向右为正，约 50Hz 平滑后）。
     * 独立流：只有声场页的偏航读数叶子节点收集，不驱动整页重组。
     */
    val headYawDegrees: StateFlow<Float>
        get() = EMPTY_HEAD_YAW

    /**
     * 全部已缓存的本地分析特征（BPM/调性/能量），键为「平台枚举名|id」，
     * 与 MoodRadio.featureKey 同形。情绪电台组单用；没分析过的歌不在表里，
     * 调用方如实降级，不编造。默认空表给 fake/替身。
     */
    suspend fun audioFeaturesSnapshot(): Map<String, SongAudioFeatures> = emptyMap()

    fun setQueue(songs: List<Song>, startIndex: Int = 0)

    /**
     * 播放 [song]（队列为 [queue]）。
     *
     * 若 [song] 与当前曲同复合键（source+id），语义是 toggle 暂停/继续，
     * 不是从头重播——列表里再点一次正在播的歌就是暂停（主流播放器行为）。
     */
    fun play(song: Song, queue: List<Song> = listOf(song))

    /** 队列里直接跳到某一首（队列页点击）；点当前 index 同样是 toggle */
    fun playAt(index: Int)

    /** 「下一首播放」：插到当前曲之后；无队列/无当前曲时等同 [play] */
    fun playNext(song: Song) = Unit

    /** 加到队尾；无队列/无当前曲时等同 [play]（开始播），否则不打断当前播放 */
    fun enqueue(song: Song) = Unit

    /**
     * 列表可见时的投机预解析：搜索结果/歌单刚展示时把排在最前的
     * 候选直链提前解析进缓存，用户点下去时首曲解析直接命中，
     * 省掉整段解析往返。实现方负责节流（只前 1~2 首、计费网络
     * 收紧、省流量模式不发、已缓存跳过），调用方只管把可见列表
     * 原样传进来；不改变播放状态、不打断当前播放，失败静默。
     * 默认空实现：fake/替身不用补。
     */
    fun prefetchCandidates(songs: List<Song>) = Unit

    /** 从队列删一首；删的是当前曲则播下一首（队尾则按模式绕回/上一首），删空则停 */
    fun removeFromQueue(index: Int) = Unit

    /** 队列内移动一首（拖拽排序）；当前曲身份不变，只变下标 */
    fun moveInQueue(from: Int, to: Int) = Unit

    /** 清空队列但保留当前曲继续播 */
    fun clearQueue() = Unit

    /** 错误后重试当前曲：清缓存重新解析并播放 */
    fun retryCurrent() = Unit

    /**
     * 把当前曲换成 [song]（手动换源选了其他平台版本）：队列其余曲目与
     * 当前下标不变，从原进度继续。无当前曲时等同 [play]。
     */
    fun replaceCurrent(song: Song) = play(song)

    fun setPlayMode(mode: PlayMode)
    /** 音质档位，改变后当前曲目会按新档位重新取地址 */
    fun setQuality(quality: AudioQuality)

    fun pause()

    fun resume()

    fun toggle()

    fun next()

    fun previous()

    fun seekTo(positionMs: Long)

    /** 主增益（1.0 = 原样），在 C 层做增益与限幅 */
    fun setGain(gain: Float)

    fun stop()

    fun release()

    /**
     * 设置 31 段均衡器（P2-①）。
     *
     * enabled = false 时音频链路必须逐字节透传——这条在 C 侧由 memcpy 保证，
     * 不依赖调用方谨慎。
     *
     * 默认空实现：不是所有播放器实现都支持 EQ，接口层不强制。
     *
     * [presetName] / [customName] 是这条曲线的身份（内置预设枚举名 / 用户
     * 自存曲线名，手改曲线时都传 null），只用于持久化后重启恢复界面高亮，
     * 不影响声音；声音只由 [enabled] + [gainsDb] 决定。
     */
    fun setEq(
        enabled: Boolean,
        gainsDb: FloatArray,
        presetName: String? = null,
        customName: String? = null,
        /** false = 拖动中的实时预览，只下发引擎不落盘；松手时再以 true 提交一次 */
        persist: Boolean = true,
    ) = Unit

    /** 环绕：mode 0=关 1=声场 2=沉浸 3=旋转 */
    fun setSurround(mode: Int, amount: Float, speedHz: Float) = Unit

    /**
     * 混响：preset 0=关 1=电话 2=教室 3=大厅 4=电影院 5=卫生间。
     * @param irWav 脉冲响应 wav 字节；为 null 时用已装载的 IR（没有就回退算法混响）
     */
    fun setReverb(preset: Int, wet: Float, irWav: ByteArray? = null) = Unit

    /** 干/湿双音量：原声 0~1，效果 0~2.4（240%） */
    fun setReverbMix(dry: Float, wetGain: Float) = Unit

    /**
     * 最近一次换混响房间时，真实 IR 到底装上没有。
     * 界面显示"真实 IR / 算法内核"必须读这个值，而不是自己去猜。
     */
    val reverbIrReady: Boolean
        get() = false


    /**
     * 头追空间音频开关。
     * @return true = 真的可用；false = 这轮不可用（没链上 Steam Audio SDK）
     */
    /** 升频目标率：0 = 关，96000 / 192000 = 目标输出率 */
    fun setHiresTarget(targetRate: Int) = Unit

    fun setHrtf(enabled: Boolean): Boolean = false


    /** 头部朝向：右(3)+上(3)+前(3)，由传感器线程高频调用 */
    fun setHrtfListener(values: FloatArray) = Unit




    /**
     * 味精（模拟黑胶 / 胆机）。enabled = false 时必须完全旁路。
     */
    fun setVinyl(
        enabled: Boolean,
        amount: Float,
        tube: Boolean,
        noise: Boolean,
        wow: Boolean,
    ) = Unit

    // ---------- 播放类功能（倍速/变调/淡化/无缝/响度/定时/A-B） ----------
    // 全部默认空实现：旧 fake/替身不用补成员也能编译。

    /** 倍速 0.5-2.0（保调）；持久化，重启恢复 */
    fun setSpeed(speed: Float) = Unit

    /**
     * 瞬时倍速（保调）：只下发引擎 + 更新状态，**不落盘**。
     * 变速训练逐 tick 渐变用它（每 tick 写偏好既费电又冲掉用户
     * 原倍速）；训练到点/取消时调用方用 [setSpeed] 提交最终值
     * 或恢复原值。默认回退 [setSpeed] 给 fake/替身。
     */
    fun setSpeedTransient(speed: Float) = setSpeed(speed)

    /** 变调（半音 -6..+6，0 = 原调）；持久化 */
    fun setPitchSemitones(semitones: Int) = Unit

    /** 切歌淡入淡出时长 ms（0 = 关，上限 12000）；持久化 */
    fun setCrossfadeMs(ms: Int) = Unit

    /** 无缝播放开关；持久化 */
    fun setGaplessEnabled(enabled: Boolean) = Unit

    /** 响度均衡开关 + 目标 Integrated LUFS（-20..-12）；持久化 */
    fun setLoudness(enabled: Boolean, targetDb: Float) = Unit

    /** 人声：mode 0=原唱 1=伴奏 2=人声增强，strength 0..1；持久化 */
    fun setVocal(mode: Int, strength: Float) = Unit

    /**
     * 四段压缩 + 激励器：preset 0..3 为内核预设、4 自定义（仅高亮标记，
     * 声音由显式参数决定）；gain/threshold/ratio 各 4 段，exciter 0..1。
     * 持久化，重启恢复。关闭时逐字节直通。
     */
    fun setMultiband(
        enabled: Boolean,
        preset: Int,
        gainDb: List<Float>,
        thresholdDb: List<Float>,
        ratio: List<Float>,
        exciter: Float,
    ) = Unit

    /**
     * 动态范围扩展器：mode 0 向下（压低阈值以下）1 向上（抬高阈值以上），
     * thresholdDb -60..0，ratio 1..10，attackMs 0.1..100，
     * releaseMs 10..1000。挂在 EQ 后、多段压缩前，与多段压缩可共存
     * 但方向相反。持久化，重启恢复；关闭时逐字节直通。
     */
    fun setExpander(
        enabled: Boolean,
        mode: Int,
        thresholdDb: Float,
        ratio: Float,
        attackMs: Float,
        releaseMs: Float,
    ) = Unit

    /**
     * 房间声学修正 EQ：扫频测量生成的 31 段校正曲线（链尾独立
     * EQ31 实例，不覆盖用户 EQ）。[gainsDb] 恒 31 段、钳在
     * -12..+6dB；[strength] 0..1 缩放全部增益；[profileName]
     * 是房间档案名（仅标识）。持久化，重启恢复。
     */
    fun setRoomEq(
        enabled: Boolean,
        profileName: String?,
        gainsDb: List<Float>,
        strength: Float,
    ) = Unit

    /**
     * 切换卷积 IR 来源到合成场馆 / 用户导入（IR 库）。
     * kind 1 = 合成（[synthId] 见 IrLibrary.SYNTH_VENUES），
     * kind 2 = 导入（[importedId] 见 IrLibraryStore）。
     * 切回内置房间用 [setReverb]（选房间即切回）。
     * @return true = IR 已解析并装载；false = 场馆/文件不存在，
     * 当前混响保持不变（不假装切换成功）
     */
    fun setCustomIr(
        kind: Int,
        synthId: String?,
        importedId: String?,
    ): Boolean = false

    /**
     * 只调混响效果量（0..1），不换房间/IR：合成/导入 IR 激活时
     * 播放页推子走这里，避免误触发内置房间重装把自定义 IR 冲掉。
     */
    fun setReverbWet(wet: Float) = Unit

    /**
     * 高质量变速/变调开关：开走相位声码器（延迟约 93ms@44.1k、音色好），
     * 关走 Media3 Sonic（低延迟）。倍速/变调入口不变；持久化。
     */
    fun setHqStretch(enabled: Boolean) = Unit

    /** 耳机校正 EQ：开关 / 型号 id / 强度 0..1；持久化 */
    fun setHeadphoneEq(enabled: Boolean, profile: Int, strength: Float) = Unit

    /** Crossfeed 串音强度 0..1（0 = 关）；持久化 */
    fun setCrossfeed(strength: Float) = Unit

    /** 8D 旋转：开关 / 速度 Hz（0.02..0.5）/ 强度 0..1；持久化 */
    fun setOrbit8d(enabled: Boolean, speedHz: Float, strength: Float) = Unit

    /**
     * 相位/电平分析快照（专业分析仪，UI 线程节流约 15fps 调）；
     * 无新数据/不可用返回 null，调用方保留上一帧。默认 null 给 fake。
     */
    fun analyzerSnapshot(): com.yieyu.core.nativebridge.AnalyzerSnapshot? = null

    /**
     * 空间声场手动定位：拖动声源到 (x, y)，立即生效（逐采样平滑）。
     * [persist] = false 是拖动中的预览，只下发不落盘；松手再提交一次。
     */
    fun setSpatialPlacement(
        enabled: Boolean,
        x: Float,
        y: Float,
        persist: Boolean = true,
    ) = Unit

    /**
     * 头部追踪空间音频开关 + 灵敏度 0.5–1.5。开时以当前朝向为正前
     * （自动校准一次），转头声源留在原地；与手动定位叠加（手动位置
     * 是世界锚点）。关时传感器注销、零耗电。
     * @return true = 传感器真的启动；false = 设备无可用传感器（如实标注）
     */
    fun setHeadTracking(enabled: Boolean, sensitivity: Float): Boolean = false

    /** 头部追踪校准（回正）：当前朝向重新定为正前方 */
    fun calibrateHeadTracking() = Unit

    /**
     * 个人 HRTF（参数化近似，非实测）：开关 / A-B（true 个人档案、
     * false 通用档案）/ 头围 cm / 耳高 mm / 耳宽 mm。持久化、重启恢复；
     * [persist] = false 是拖滑杆预览不落盘。
     */
    fun setPersonalHrtf(
        enabled: Boolean,
        abPersonal: Boolean,
        headCircumferenceCm: Float,
        earHeightMm: Float,
        earWidthMm: Float,
        persist: Boolean = true,
    ) = Unit

    /** 修复（去削波+降噪）两项开关+强度 0..1；持久化 */
    fun setRestore(
        declipEnabled: Boolean,
        declipStrength: Float,
        denoiseEnabled: Boolean,
        denoiseStrength: Float,
    ) = Unit

    /** 首尾静音裁剪开关；持久化 */
    fun setSilenceTrim(enabled: Boolean) = Unit

    /**
     * 听力保护输出上限：开时增益链总增益封顶到 [capDb]
     * （相对满幅 -24..0dB），立即生效并持久化，重启恢复。
     */
    fun setHearingCap(enabled: Boolean, capDb: Float) = Unit

    /** 蓝牙 / 车载歌词策略；持久化，立即改写会话 metadata（不重建播放源） */
    fun setCarLyricMode(mode: CarLyricMode) = Unit

    /**
     * 当前歌词行（车载歌词数据源）：由 NowPlayingLyricStore 按进度推送，
     * [line] 为 null = 无歌词行（前奏 / 无歌词）；[songKey] 是这行所属歌曲的
     * source|id，写入方靠它防切歌串台。界面层不要直接调。
     */
    fun setCarLyricLine(line: String?, songKey: String?) = Unit

    /**
     * 音乐上岛歌词：整首 LRC 的 lyricInfo JSON（ColorOS 流体云/锁屏歌词
     * 读取的会话 metadata extras 键），由 app 层 LyricPushController
     * 在开关打开时推送；[json] 为 null 表示清除。[songKey] 防切歌串台。
     * 写进去不等于系统一定上岛——是否显示取决于系统版本与白名单。
     */
    fun setIslandLyric(json: String?, songKey: String?) = Unit

    /**
     * 声音打断策略三档（暂停续播 / 压低音量 / 共同播放）+ 耳机拔出暂停。
     * 持久化且立即生效；默认空实现给 fake/替身。
     */
    fun setAudioFocusBehavior(behavior: AudioFocusBehavior, pauseOnNoisy: Boolean) = Unit

    /**
     * 省流量模式：计费网络上把之后解析的音质封顶到 [quality]，
     * 回到 WiFi 自动恢复用户档位；不打断当前播放。持久化。
     */
    fun setDataSaver(enabled: Boolean, quality: AudioQuality) = Unit

    /**
     * 定时关闭：[minutes] 非空 = 到时暂停；[stopAfterCurrent] = 播完当前曲停。
     * 两者都空/false 等同取消。不持久化（重启不该还挂着昨晚的定时）。
     */
    fun setSleepTimer(minutes: Int?, stopAfterCurrent: Boolean) = Unit

    fun cancelSleepTimer() = Unit

    /**
     * 音乐闹钟渐强因子 0..1：与淡化包络、焦点压低是三条独立增益线，
     * 相乘下发，谁都不踩谁。**不持久化**——进程被杀后自动回 1，
     * 不会把音量永久留在渐强半路（这也是不用 setGain 的原因：
     * 主增益会落盘）。闹钟结束/取消时调用方必须恢复 1。
     */
    fun setAlarmFadeFactor(factor: Float) = Unit

    /** 设 A 点（当前进度）；设 A 时若已有 B 且 B<=A，清 B */
    fun setAbLoopA() = Unit

    /** 设 B 点（当前进度）；必须晚于 A 至少 1 秒，否则忽略 */
    fun setAbLoopB() = Unit

    fun clearAbLoop() = Unit

    // ---------- 左右平衡 / 单耳 / 播客 / 倒放（新功能批 D 线） ----------

    /** 左右平衡 -1..1 + 单耳混音；持久化，下一块缓冲即生效不顿 */
    fun setChannelBalance(balance: Float, monoMode: MonoMode) = Unit

    /**
     * 播客/有声书模式开关 + 跳过静音。开播客顺带开高质量变速
     * （人声倍速保清晰，之后可单独关）；进度记忆/书签/章节只对
     * 本地文件与已下载内容生效。持久化。
     */
    fun setPodcastMode(enabled: Boolean, skipSilence: Boolean) = Unit

    /** 在当前进度加书签（本地/已下载内容）；返回是否加上（同点去重） */
    fun addPodcastBookmark(note: String = ""): Boolean = false

    fun removePodcastBookmark(positionMs: Long) = Unit

    /** 在当前进度加手动章节；返回是否加上（与已有章节同点去重） */
    fun addPodcastChapter(title: String): Boolean = false

    fun removePodcastChapter(startMs: Long) = Unit

    /** 跳到章节起点（手动/内嵌都可）；位置即媒体时间 */
    fun seekToChapter(startMs: Long) = seekTo(startMs)

    /**
     * 渲染当前曲的倒放版并返回可播的本地 Song（整首解码翻转落盘缓存）。
     * 只支持本地/已下载文件；在线流抛 IllegalStateException 如实说明。
     * [onProgress] 0..1。默认实现直接失败，fake 不用补。
     */
    suspend fun renderReversed(
        song: Song,
        onProgress: (Float) -> Unit = {},
    ): Song = throw IllegalStateException("当前播放器不支持倒放渲染")

    /**
     * 以指定起始进度播放（倒放切入/退出保内容点用）：
     * 队列与下标语义同 [play]，但首曲落地时 seek 到 [startPositionMs]。
     */
    /**
     * USB DAC 直通开关：开且 DAC 在场时旁路全部音效并钉路由；
     * 无设备时只是意图（插上自动生效），界面如实显示未生效。持久化。
     */
    fun setUsbBitPerfect(enabled: Boolean) = Unit

    /**
     * DoP（DSD over PCM）开关：仅直通生效且 DAC 报告载波率+24bit 时
     * 真正启用（判定见 BitPerfectLogic.dopAvailability），否则 DSD
     * 照常转 PCM 并在状态里说明原因。持久化；当前曲是 DSD 时立即重建。
     */
    fun setDopEnabled(enabled: Boolean) = Unit

    fun playAtPosition(song: Song, queue: List<Song>, startPositionMs: Long) {
        play(song, queue)
        if (startPositionMs > 0L) seekTo(startPositionMs)
    }

    companion object {
        /** [positionMs] 的默认替身：共享恒 0 流，不给每个 fake 各造一个 */
        val EMPTY_POSITION_MS: StateFlow<Long> = MutableStateFlow(0L)

        /** [waveform] 的默认替身：共享恒空流 */
        val EMPTY_BEAT_PULSE: StateFlow<Float> = MutableStateFlow(0f)
        val EMPTY_HEAD_YAW: StateFlow<Float> = MutableStateFlow(0f)
        val EMPTY_WAVEFORM: StateFlow<WaveformState> =
            MutableStateFlow(WaveformState.EMPTY)
    }
}
