package com.yieyu.core.domain.repository

/**
 * 其他应用出声时本机的行为。
 *
 * 只做两种，因为这两种**真的能测出来**：共同播放（不抢焦点）、暂停播放（抢焦点）。
 * 「压低音量」需要自己接管系统焦点的淡入淡出，做不好就是音量抽搐，先不假装支持。
 */
enum class AudioFocusBehavior(val label: String) {
    NONE("共同播放"),
    PAUSE("暂停播放"),
}

/**
 * 播放相关设置（照搬真正有用的那几个，不搬一堆没人点的开关）。
 *
 * 新增一项的判断标准：**关掉它，用户会明显感觉不对**。凑数的开关只会让设置页变废。
 */
data class PlaybackOptions(
    /** 一首歌彻底取不到链时，自动跳下一首（队列只有一首 / 单曲循环时不跳） */
    val autoSkipOnError: Boolean = true,
    /** 其他应用播放时：共同播放 / 暂停播放 */
    val audioFocus: AudioFocusBehavior = AudioFocusBehavior.PAUSE,
    /** 冷启动后，如果上次有队列，自动接着播 */
    val autoPlayOnStart: Boolean = false,
    /** 倍速（保调，Media3 Sonic）：0.5-2.0 */
    val speed: Float = 1f,
    /** 变调（半音）：-6..+6，0 = 原调 */
    val pitchSemitones: Int = 0,
    /** 切歌淡入淡出时长 ms：0 = 关，上限 12000 */
    val crossfadeMs: Int = 0,
    /** 无缝播放：提前解析下一首直链并换成真实地址让 ExoPlayer 预备下一源 */
    val gaplessEnabled: Boolean = true,
    /** 响度均衡：按输入 RMS 慢速调整增益，把不同歌拉到同一目标响度 */
    val loudnessEnabled: Boolean = false,
    /** 响度目标（输入 RMS，dBFS）：-24..-8，默认 -16 */
    val loudnessTargetDb: Float = -16f,
) {
    /** 钳制全部数值：持久化被写脏 / NaN 时回退安全值，绝不把非法值喂给播放器 */
    fun normalized(): PlaybackOptions = copy(
        speed = if (speed.isFinite()) speed.coerceIn(0.5f, 2f) else 1f,
        pitchSemitones = pitchSemitones.coerceIn(-6, 6),
        crossfadeMs = crossfadeMs.coerceIn(0, 12_000),
        loudnessTargetDb = if (loudnessTargetDb.isFinite()) {
            loudnessTargetDb.coerceIn(-24f, -8f)
        } else {
            -16f
        },
    )
}

interface PlaybackSettings {
    fun options(): PlaybackOptions
    fun update(options: PlaybackOptions)
}
