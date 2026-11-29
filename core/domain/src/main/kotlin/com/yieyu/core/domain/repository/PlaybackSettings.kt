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
)

interface PlaybackSettings {
    fun options(): PlaybackOptions
    fun update(options: PlaybackOptions)
}
