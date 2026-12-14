package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality

/**
 * 其他应用出声时本机的行为（焦点策略纯逻辑见 core:player 的
 * AudioInterruptionPolicy，Android 侧由 AudioInterruptionController 执行）。
 *
 * - [NONE] 共同播放：不请求音频焦点，和别的 App 一起响；
 * - [PAUSE] 暂停播放：抢焦点；被临时打断（来电/导航）暂停、焦点回来自动续播，
 *   被永久抢走（别的播放器开播）暂停且不自动续播；
 * - [DUCK] 压低音量：可压低的临时打断（导航提示音这类）只把音量压到
 *   用户设定的百分比（[AudioFocusConfig.duckPercent]，默认 20%）继续播、
 *   提示结束恢复；不可压低的临时打断（来电）仍暂停并在结束后自动续播。
 */
enum class AudioFocusBehavior(val label: String) {
    NONE("共同播放"),
    PAUSE("暂停播放"),
    DUCK("压低音量"),
}

/**
 * 声音打断配置（行为 + 耳机拔出 + duck 目标音量收成一个对象，
 * 设置模型/持久化/备份/ViewModel/播放器参数传递全走它，不再
 * 三个参数到处传）。
 *
 * duck 百分比只在 Controller 层把 Policy 的压低目标映射成
 * 用户值：Policy/TLA 状态机只认「压低/不压低」两态，28 条
 * 不变量不因音量数值变化而动。默认 20% 与旧固定系数同口径，
 * 存量用户听感不变；范围 5%–80%（再低等于静音、再高压不住
 * 导航语音，都不是 duck 的本意）。
 */
data class AudioFocusConfig(
    val behavior: AudioFocusBehavior = AudioFocusBehavior.PAUSE,
    /**
     * 耳机拔出 / 蓝牙断开（AUDIO_BECOMING_NOISY）时自动暂停。
     * 默认开：不暂停的话声音会突然从外放窜出来。重新插上不自动出声，
     * 避免耳机没戴好就响。与焦点策略独立（共同播放时也生效）。
     */
    val pauseOnNoisy: Boolean = true,
    /** DUCK 档压低到的音量百分比（5–80，默认 20） */
    val duckPercent: Int = DEFAULT_DUCK_PERCENT,
) {
    /** 钳制后的压低系数；脏值不经 normalized 也喂不出界 */
    val duckFactor: Float
        get() = duckPercent.coerceIn(MIN_DUCK_PERCENT, MAX_DUCK_PERCENT) / 100f

    fun normalized(): AudioFocusConfig = copy(
        duckPercent = duckPercent.coerceIn(MIN_DUCK_PERCENT, MAX_DUCK_PERCENT),
    )

    /**
     * Policy 目标系数 → 实际下发系数：压低态（<1）映射成用户
     * 百分比，未压低（1）与脏输入原样不压——改百分比不能把
     * 正常播放的音量压下去。
     */
    fun mapDuckTarget(policyFactor: Float): Float =
        if (policyFactor.isFinite() && policyFactor < 1f) duckFactor else 1f

    companion object {
        const val MIN_DUCK_PERCENT = 5
        const val MAX_DUCK_PERCENT = 80
        const val DEFAULT_DUCK_PERCENT = 20
    }
}

/**
 * 蓝牙 / 车载歌词策略：把当前歌词行写进 MediaSession metadata 的哪一栏。
 *
 * 车机 / 耳机只认 AVRCP 的标题、艺人、专辑三栏（没有歌词栏），所以只能借栏：
 * - [TITLE] 歌词行占标题，歌名挪到艺人栏、原艺人挪到专辑栏（信息不丢，但歌名不在大字位）；
 * - [SUBTITLE] 歌名保留标题，歌词行占艺人栏（副标题），原艺人挪到专辑栏；
 * - [OFF] 不借栏，metadata 原样。
 *
 * 能不能真的在车机 / 耳机上看到歌词，取决于对方协议与固件是否刷新 metadata，
 * App 这边只能保证把歌词行按策略写进会话、且节流不刷爆蓝牙链路。
 */
enum class CarLyricMode(val label: String) {
    OFF("关"),
    TITLE("歌词作标题"),
    SUBTITLE("歌词作副标题"),
}

/**
 * 播放相关设置（照搬真正有用的那几个，不搬一堆没人点的开关）。
 *
 * 新增一项的判断标准：**关掉它，用户会明显感觉不对**。凑数的开关只会让设置页变废。
 */
data class PlaybackOptions(
    /**
     * 旧字段镜像：真值在 [failurePolicy] 的跳歌步，normalized() 同步。
     * 保留字段名是为备份格式兼容；新代码读 failurePolicy，不要再写它。
     */
    val autoSkipOnError: Boolean = true,
    /** 失败三步策略（换服务/降质/跳歌可排序可开关，见 FailurePolicy） */
    val failurePolicy: FailurePolicy = FailurePolicy.DEFAULT,
    /** 声音打断配置：其他应用出声时行为 / 耳机拔出暂停 / duck 目标音量 */
    val audioFocusConfig: AudioFocusConfig = AudioFocusConfig(),
    /** 冷启动后，如果上次有队列，自动接着播 */
    val autoPlayOnStart: Boolean = false,
    /** 倍速（保调，Media3 Sonic）：0.5-2.0 */
    val speed: Float = 1f,
    /** 变调（半音）：-6..+6，0 = 原调 */
    val pitchSemitones: Int = 0,
    /**
     * 高质量变速/变调：true 走 C++ 相位声码器（音色保持好、固定延迟约
     * 93ms@44.1k），false 走 Media3 Sonic（低延迟、易颤音）。
     * 入口只有一套倍速/变调，这只是实现选择；进度语义两条路一致。
     */
    val hqStretch: Boolean = false,
    /** 切歌淡入淡出时长 ms：0 = 关，上限 12000 */
    val crossfadeMs: Int = 0,
    /** 无缝播放：提前解析下一首直链并换成真实地址让 ExoPlayer 预备下一源 */
    val gaplessEnabled: Boolean = true,
    /** 响度均衡：按 EBU R128 Integrated LUFS 慢速调整增益，把不同歌拉到同一目标响度 */
    val loudnessEnabled: Boolean = false,
    /**
     * 响度目标（Integrated LUFS）：-20..-12，默认 -16。
     * 字段名保留 loudnessTargetDb（持久化键/备份格式不迁移）：旧语义是
     * 输入 RMS dBFS（-24..-8），数值恰好与 LUFS 目标同量级，存量值
     * 钳进新范围直接沿用，用户听感目标基本不变。
     */
    val loudnessTargetDb: Float = -16f,
    /** 首尾静音裁剪：测到首部静音跳过、尾部静音提前切歌（默认关，不替用户做主） */
    val silenceTrimEnabled: Boolean = false,
    /** 蓝牙 / 车载歌词策略（默认关：借栏会改通知栏 / 锁屏显示，不替用户做主） */
    val carLyricMode: CarLyricMode = CarLyricMode.OFF,
    /** 省流量模式：计费网络（移动数据 / 计费热点）上自动封顶播放音质 */
    val dataSaverEnabled: Boolean = false,
    /** 省流量时播放音质上限（只封顶、不抬升：用户档位更低时仍用用户档位） */
    val dataSaverQuality: AudioQuality = AudioQuality.STANDARD,
    /**
     * 听力保护：应用内输出上限开关。开时增益链总增益（主增益 ×
     * 响度增益）被封顶到 [hearingCapDb]（相对满幅 dB，-24..0），
     * 在唯一下发点强制，重启/切歌都绕不过。注意这是相对电平上限，
     * 不是校准声压级——系统音量仍归用户，界面另有高音量提醒。
     */
    val hearingCapEnabled: Boolean = false,
    /** 输出上限（相对满幅 dB，-24..0，默认 -6） */
    val hearingCapDb: Float = -6f,
    /**
     * 播客 / 有声书模式：跳过静音 + 本地/已下载内容进度记忆 +
     * 书签/章节。倍速与清晰度仍走 speed/hqStretch 同一套入口，
     * 开播客时播放器顺带打开高质量变速（人声倍速更清晰），
     * 用户之后可单独关。默认关，不替听歌的人做主。
     */
    val podcastMode: Boolean = false,
    /** 播客模式下跳过静音段（Media3 SilenceSkipping，进度语义自动对齐） */
    val podcastSkipSilence: Boolean = true,
) {
    /**
     * 当前网络下真正用于解析的音质档位：省流量开且网络计费时取
     * min(用户档位, 省流量上限)，否则用户档位原样（WiFi 恢复即自动回用户档）。
     * 只影响之后解析的歌（下一首 / 重解析），不打断正在播的这一首。
     */
    fun effectiveQuality(userQuality: AudioQuality, meteredNetwork: Boolean): AudioQuality =
        if (dataSaverEnabled && meteredNetwork &&
            dataSaverQuality.ordinal < userQuality.ordinal
        ) {
            dataSaverQuality
        } else {
            userQuality
        }

    /** 省流量是否正在封顶（开关开 + 计费网络 + 上限低于用户档位） */
    fun dataSaverActive(userQuality: AudioQuality, meteredNetwork: Boolean): Boolean =
        effectiveQuality(userQuality, meteredNetwork) != userQuality

    /** 钳制全部数值：持久化被写脏 / NaN 时回退安全值，绝不把非法值喂给播放器 */
    fun normalized(): PlaybackOptions = copy(
        audioFocusConfig = audioFocusConfig.normalized(),
        failurePolicy = failurePolicy.normalized(),
        autoSkipOnError = failurePolicy.normalized().skipEnabled,
        speed = if (speed.isFinite()) speed.coerceIn(0.5f, 2f) else 1f,
        pitchSemitones = pitchSemitones.coerceIn(-6, 6),
        crossfadeMs = crossfadeMs.coerceIn(0, 12_000),
        loudnessTargetDb = if (loudnessTargetDb.isFinite()) {
            loudnessTargetDb.coerceIn(-20f, -12f)
        } else {
            -16f
        },
        hearingCapDb = if (hearingCapDb.isFinite()) {
            hearingCapDb.coerceIn(-24f, 0f)
        } else {
            -6f
        },
    )
}

interface PlaybackSettings {
    fun options(): PlaybackOptions
    fun update(options: PlaybackOptions)
}
