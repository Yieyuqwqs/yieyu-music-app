package com.yieyu.core.player.playback

import kotlin.math.pow
import kotlin.math.sqrt

/** 播放类新功能的纯函数：倍速/变调/淡入淡出/响度均衡的数值都在这里，不碰 ExoPlayer、不碰 native，
 * JVM 单测直接覆盖。 */
object PlaybackFeatureMath {

    /** 半音 -> 频率比（+12 = 高八度 = 2.0）。钳到 ±12 防非法值。 */
    fun pitchRatio(semitones: Int): Float =
        2.0.pow(semitones.coerceIn(-12, 12) / 12.0).toFloat()

    /** 淡出包络：剩余 [remainingMs] / 淡化总长 [fadeMs] -> 音量 0..1。等功率曲线（sqrt）：
     * 听感上比线性更匀。 */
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

    /** R128 响度均衡决策：当前增益 [currentDb] 下一 tick 应挪到哪（dB）。返回 null
     * = 冻结不动（没测出/静音段），调用方保持现增益。 */
    fun loudnessDecisionDb(
        currentDb: Float,
        integratedLufs: Double,
        shortTermLufs: Double,
        truePeakDbtp: Double,
        targetLufs: Float,
        elapsedSeconds: Double,
        dtSeconds: Float,
    ): Float? {
        if (!currentDb.isFinite() || !targetLufs.isFinite() ||
            !dtSeconds.isFinite() || dtSeconds <= 0f
        ) {
            return null
        }
        // 当前正处静音段（Short-term 不过门限）：冻结，哪怕 Integrated
        // 已有值也不在静音里挪增益（下一段一进来音量就变了）
        if (!shortTermLufs.isFinite() || shortTermLufs <= LOUDNESS_GATE_LUFS) {
            return null
        }
        val measured = when {
            elapsedSeconds >= LOUDNESS_INTEGRATED_AFTER_SECONDS &&
                integratedLufs.isFinite() -> integratedLufs
            else -> shortTermLufs
        }
        var desired = (targetLufs - measured.toFloat())
            .coerceIn(-MAX_LOUDNESS_GAIN_DB, MAX_LOUDNESS_GAIN_DB)
        if (truePeakDbtp.isFinite()) {
            desired = minOf(desired, (TRUE_PEAK_CEILING_DBTP - truePeakDbtp).toFloat())
        }
        val diff = desired - currentDb
        if (kotlin.math.abs(diff) <= LOUDNESS_DEAD_ZONE_DB) return currentDb
        val maxRise = LOUDNESS_MAX_RISE_DB_PER_SEC * dtSeconds
        val maxFall = LOUDNESS_MAX_FALL_DB_PER_SEC * dtSeconds
        return currentDb + diff.coerceIn(-maxFall, maxRise)
    }

    /** dB -> 线性增益。结果恒 >0，满足 C 层增益契约（gain<=0 回退 1.0）。 */
    fun dbToGain(db: Float): Float =
        if (db.isFinite()) 10.0.pow(db / 20.0).toFloat() else 1f

    const val MAX_LOUDNESS_GAIN_DB = 12f

    /** Short-term 低于这个电平视为静音/极弱，冻结增益不追噪声 */
    const val LOUDNESS_GATE_LUFS = -50.0

    /** 前几秒用 Short-term 顶替尚在累积的 Integrated */
    const val LOUDNESS_INTEGRATED_AFTER_SECONDS = 3.0

    /** 目标与当前差不到这个数就不动，防抖 */
    const val LOUDNESS_DEAD_ZONE_DB = 0.3f

    /** 增益限速：上升慢（防突然变响）、下降稍快（防持续过响） */
    const val LOUDNESS_MAX_RISE_DB_PER_SEC = 0.5f
    const val LOUDNESS_MAX_FALL_DB_PER_SEC = 1.0f

    /** 真峰值天花板：施加增益后 TP 不得超过 -1dBTP */
    const val TRUE_PEAK_CEILING_DBTP = -1.0
}
