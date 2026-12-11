package com.yieyu.core.domain.model

import kotlin.math.roundToInt

/**
 * 一首歌的本地音频特征（BPM / 调性 / 能量），由 C++ 内核在播放时
 * 流式分析得出（频谱通量自相关 + 色度图模板相关），结果按歌曲缓存，
 * 不重复算。未知字段为 null——数据不足就如实未知，绝不编数。
 *
 * 这是给后续功能打底的数据结构：
 * - 配速歌单：[bpm] + [bpmConfidence]（跑步步频匹配）；
 * - 情绪歌单：[energy] + [keyMinor]（能量高低 × 大小调粗分情绪）；
 * - 调性相容混音/续播：[keyPc] + [keyMinor]（五度圈距离）。
 * 用之前先看置信度：低置信的数只配展示，不配拿去做歌单决策。
 */
data class SongAudioFeatures(
    /** BPM；null = 未知（数据不足/节拍不明显） */
    val bpm: Float? = null,
    /** BPM 置信度 0..1 */
    val bpmConfidence: Float = 0f,
    /** 主音音级 0=C .. 11=B；null = 未知 */
    val keyPc: Int? = null,
    /** true = 小调，false = 大调；keyPc=null 时无意义 */
    val keyMinor: Boolean = false,
    /** 调性置信度 0..1 */
    val keyConfidence: Float = 0f,
    /** 能量 0..1（RMS 慢速估计；静音趋 0） */
    val energy: Float = 0f,
    /** 得出这组特征时已累积分析的时长（秒）；越长越可信 */
    val analyzedSeconds: Float = 0f,
    /** 分析算法版本；内核口径大改时递增，旧缓存自动失效重算 */
    val algorithmVersion: Int = CURRENT_ALGORITHM_VERSION,
) {
    val hasBpm: Boolean get() = bpm != null && bpm > 0f
    val hasKey: Boolean get() = keyPc != null && keyPc in 0..11

    /** 配速歌单可用：有 BPM 且置信度过线 */
    val usableForPace: Boolean
        get() = hasBpm && bpmConfidence >= PACE_MIN_CONFIDENCE

    /** 情绪歌单可用：能量有测到且调性置信度过线 */
    val usableForMood: Boolean
        get() = hasKey && keyConfidence >= MOOD_MIN_CONFIDENCE &&
            analyzedSeconds >= MOOD_MIN_SECONDS

    /** 歌曲信息一行摘要，如「128 BPM · 置信 82%」；未知如实说 */
    val bpmSummary: String
        get() = if (hasBpm) {
            "${bpm!!.roundToInt()} BPM · 置信 ${(bpmConfidence * 100).roundToInt()}%"
        } else {
            "未知（节拍不明显）"
        }

    /** 歌曲信息一行摘要，如「C 大调 · 置信 76%」；未知如实说 */
    val keySummary: String
        get() = if (hasKey) {
            "${KEY_NAMES[keyPc!!]} ${if (keyMinor) "小调" else "大调"}" +
                " · 置信 ${(keyConfidence * 100).roundToInt()}%"
        } else {
            "未知（调性不明显）"
        }

    companion object {
        const val CURRENT_ALGORITHM_VERSION = 1
        const val PACE_MIN_CONFIDENCE = 0.45f
        const val MOOD_MIN_CONFIDENCE = 0.4f
        const val MOOD_MIN_SECONDS = 15f
        val KEY_NAMES = listOf(
            "C", "C♯", "D", "D♯", "E", "F",
            "F♯", "G", "G♯", "A", "A♯", "B",
        )
    }
}
