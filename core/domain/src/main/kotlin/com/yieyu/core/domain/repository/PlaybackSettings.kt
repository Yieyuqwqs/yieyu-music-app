package com.yieyu.core.domain.repository

import com.yieyu.core.domain.util.asBit
import com.yieyu.core.domain.util.finiteCoerceIn

import com.yieyu.core.domain.model.AudioQuality

/** 其他应用出声时本机的行为（焦点策略纯逻辑见 core:player 的 AudioInterruptionPolicy，
 * Android 侧由 AudioInterruptionController 执行）。 */
enum class AudioFocusBehavior(val label: String) {
    NONE("共同播放"),
    PAUSE("暂停播放"),
    DUCK("压低音量"),
}

/** 蓝牙 / 车载歌词策略：把当前歌词行写进 MediaSession metadata 的哪一栏。 */
enum class CarLyricMode(val label: String) {
    OFF("关"),
    TITLE("歌词作标题"),
    SUBTITLE("歌词作副标题"),
}

/** 播放相关设置（照搬真正有用的那几个，不搬一堆没人点的开关）。新增一项的判断标准：关掉它，
 * 用户会明显感觉不对。凑数的开关只会让设置页变废。 */
data class PlaybackOptions(
    /** 旧字段镜像：真值在 [failurePolicy] 的跳歌步，normalized() 同步。保留字段名是为备份格式兼容；
     * 新代码读 failurePolicy，不要再写它。 */
    val autoSkipOnError: Boolean = true,
    /** 失败三步策略（换服务/降质/跳歌可排序可开关，见 FailurePolicy） */
    val failurePolicy: FailurePolicy = FailurePolicy.DEFAULT,
    /** 其他应用播放时：共同播放 / 暂停播放 / 压低音量 */
    val audioFocus: AudioFocusBehavior = AudioFocusBehavior.PAUSE,
    /** DUCK 档压低到的音量百分比：0..100，默认 20（旧固定系数 0.2） */
    val duckVolumePercent: Int = 20,
    /** 耳机拔出 / 蓝牙断开（AUDIO_BECOMING_NOISY）时自动暂停。默认开：
     * 不暂停的话声音会突然从外放窜出来。重新插上不自动出声，避免耳机没戴好就响。与焦点策略独立（共同播放时也生效）。 */
    val pauseOnNoisy: Boolean = true,
    /** 冷启动后，如果上次有队列，自动接着播 */
    val autoPlayOnStart: Boolean = false,
    /** 倍速（保调，Media3 Sonic）：0.5-2.0 */
    val speed: Float = 1f,
    /** 变调（半音）：-6..+6，0 = 原调 */
    val pitchSemitones: Int = 0,
    /** 高质量变速/变调：true 走 C++ 相位声码器（音色保持好、固定延迟约 93ms@44.1k），
     * false 走 Media3 Sonic（低延迟、易颤音）。 */
    val hqStretch: Boolean = false,
    /** 切歌淡入淡出时长 ms：0 = 关，上限 12000 */
    val crossfadeMs: Int = 0,
    /** 无缝播放：提前解析下一首直链并换成真实地址让 ExoPlayer 预备下一源 */
    val gaplessEnabled: Boolean = true,
    /** 响度均衡：按 EBU R128 Integrated LUFS 慢速调整增益，把不同歌拉到同一目标响度 */
    val loudnessEnabled: Boolean = false,
    /** 响度目标（Integrated LUFS）：-20..-12，默认 -16。 */
    val loudnessTargetDb: Float = -16f,
    /** 首尾静音裁剪：测到首部静音跳过、尾部静音提前切歌（默认关，不替用户做主） */
    val silenceTrimEnabled: Boolean = false,
    /** 蓝牙 / 车载歌词策略（默认关：借栏会改通知栏 / 锁屏显示，不替用户做主） */
    val carLyricMode: CarLyricMode = CarLyricMode.OFF,
    /** 省流量模式：计费网络（移动数据 / 计费热点）上自动封顶播放音质 */
    val dataSaverEnabled: Boolean = false,
    /** 省流量时播放音质上限（只封顶、不抬升：用户档位更低时仍用用户档位） */
    val dataSaverQuality: AudioQuality = AudioQuality.STANDARD,
    /** 听力保护：应用内输出上限开关。开时增益链总增益（主增益 ×响度增益）被封顶到 [hearingCapDb]（相对满幅 dB，
     * -24..0），在唯一下发点强制，重启/切歌都绕不过。 */
    val hearingCapEnabled: Boolean = false,
    /** 输出上限（相对满幅 dB，-24..0，默认 -6） */
    val hearingCapDb: Float = -6f,
    /** 播客 / 有声书模式：跳过静音 + 本地/已下载内容进度记忆 +书签/章节。倍速与清晰度仍走 speed/
     * hqStretch 同一套入口，开播客时播放器顺带打开高质量变速（人声倍速更清晰），用户之后可单独关。 */
    val podcastMode: Boolean = false,
    /** 播客模式下跳过静音段（Media3 SilenceSkipping，进度语义自动对齐） */
    val podcastSkipSilence: Boolean = true,
) {
    /** 当前网络下真正用于解析的音质档位：省流量开且网络计费时取 min(用户档位, 省流量上限)，
     * 否则用户档位原样（WiFi 恢复即自动回用户档）。只影响之后解析的歌（下一首 / 重解析），不打断正在播的这一首。 */
    fun effectiveQuality(userQuality: AudioQuality, meteredNetwork: Boolean): AudioQuality {
        // 省流量封顶只在计费网络生效，其余时候上限取最高档即不封顶
        val cap = listOf(AudioQuality.entries.last(), dataSaverQuality)[
            (dataSaverEnabled && meteredNetwork).asBit()
        ]
        return listOf(userQuality, cap).minBy { it.ordinal }
    }

    /** 省流量是否正在封顶（开关开 + 计费网络 + 上限低于用户档位） */
    fun dataSaverActive(userQuality: AudioQuality, meteredNetwork: Boolean): Boolean =
        effectiveQuality(userQuality, meteredNetwork) != userQuality

    /** 钳制全部数值：持久化被写脏 / NaN 时回退安全值，绝不把非法值喂给播放器 */
    fun normalized(): PlaybackOptions = copy(
        duckVolumePercent = duckVolumePercent.coerceIn(0, 100),
        failurePolicy = failurePolicy.normalized(),
        autoSkipOnError = failurePolicy.normalized().skipEnabled,
        speed = speed.finiteCoerceIn(0.5f, 2f, 1f),
        pitchSemitones = pitchSemitones.coerceIn(-6, 6),
        crossfadeMs = crossfadeMs.coerceIn(0, 12_000),
        loudnessTargetDb = loudnessTargetDb.finiteCoerceIn(-20f, -12f, -16f),
        hearingCapDb = hearingCapDb.finiteCoerceIn(-24f, 0f, -6f),
    )
}

interface PlaybackSettings {
    fun options(): PlaybackOptions
    fun update(options: PlaybackOptions)
}
