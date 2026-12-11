package com.yieyu.core.player.playback

import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 播放类新功能的纯函数：倍速/变调/淡入淡出/响度均衡的数值都在这里，
 * 不碰 ExoPlayer、不碰 native，JVM 单测直接覆盖。
 */
object PlaybackFeatureMath {

    /** 半音 -> 频率比（+12 = 高八度 = 2.0）。钳到 ±12 防非法值。 */
    fun pitchRatio(semitones: Int): Float =
        2.0.pow(semitones.coerceIn(-12, 12) / 12.0).toFloat()

    /**
     * 淡出包络：剩余 [remainingMs] / 淡化总长 [fadeMs] -> 音量 0..1。
     * 等功率曲线（sqrt）：听感上比线性更匀。fadeMs<=0 或剩余>=fadeMs 时满音量。
     * 注意返回 0 只用于 ExoPlayer.volume 包络，**绝不能**拿去当 C 层 gain
     * （增益契约：gain<=0 回退 1.0，静音不走 gain）。
     */
    fun fadeOutVolume(remainingMs: Long, fadeMs: Int): Float {
        if (fadeMs <= 0) return 1f
        if (remainingMs >= fadeMs) return 1f
        if (remainingMs <= 0L) return 0f
        return sqrt(remainingMs.toFloat() / fadeMs).coerceIn(0f, 1f)
    }

    /** 淡入包络：已淡入 [elapsedMs] / [fadeMs] -> 音量 0..1（等功率）。 */
    fun fadeInVolume(elapsedMs: Long, fadeMs: Int): Float {
        if (fadeMs <= 0) return 1f
        if (elapsedMs >= fadeMs) return 1f
        if (elapsedMs <= 0L) return 0f
        return sqrt(elapsedMs.toFloat() / fadeMs).coerceIn(0f, 1f)
    }

    /** RMS（0..1 线性）-> dBFS；非正/非有限返回 null（静音段不参与统计）。 */
    fun rmsToDb(rms: Float): Float? {
        if (!rms.isFinite() || rms <= 0f) return null
        return (20.0 * log10(rms.toDouble())).toFloat()
    }

    /**
     * 响度均衡目标增益（dB）：把实测输入 RMS 拉到 [targetDb]。
     * 钳到 ±[MAX_LOUDNESS_GAIN_DB]：安静的歌最多抬 12dB（再多就是抬噪声），
     * 响的歌最多压 12dB。实测低于门限（间奏/静音）返回 null 表示"别动"。
     */
    fun loudnessGainDb(measuredRmsDb: Float, targetDb: Float): Float? {
        if (!measuredRmsDb.isFinite() || !targetDb.isFinite()) return null
        if (measuredRmsDb < LOUDNESS_GATE_DB) return null
        return (targetDb - measuredRmsDb).coerceIn(-MAX_LOUDNESS_GAIN_DB, MAX_LOUDNESS_GAIN_DB)
    }

    /** dB -> 线性增益。结果恒 >0，满足 C 层增益契约。 */
    fun dbToGain(db: Float): Float =
        if (db.isFinite()) 10.0.pow(db / 20.0).toFloat() else 1f

    /**
     * 慢速逼近：当前增益 dB 朝目标挪一小步（每 tick 最多 [maxStepDb]）。
     * 响度均衡是"歌与歌之间拉平"，不是压缩器——步子必须小，听不出泵动。
     */
    fun approachDb(currentDb: Float, targetDb: Float, maxStepDb: Float): Float {
        if (!currentDb.isFinite()) return targetDb
        if (!targetDb.isFinite()) return currentDb
        val diff = targetDb - currentDb
        return currentDb + diff.coerceIn(-maxStepDb, maxStepDb)
    }

    const val MAX_LOUDNESS_GAIN_DB = 12f

    /** 实测 RMS 低于这个电平视为间奏/静音，不拿它算增益 */
    const val LOUDNESS_GATE_DB = -50f
}
