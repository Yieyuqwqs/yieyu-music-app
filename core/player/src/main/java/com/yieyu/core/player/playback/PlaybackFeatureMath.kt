package com.yieyu.core.player.playback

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

    /**
     * R128 响度均衡决策：当前增益 [currentDb] 下一 tick 应挪到哪（dB）。
     * 返回 null = 冻结不动（没测出/静音段），调用方保持现增益。
     *
     * 口径（EBU R128 流式）：
     * - 主测量 = Integrated LUFS（两段门限）；前 3 秒 Integrated 还在
     *   累积、用 Short-term（3s 滑窗）顶上，3 秒后切 Integrated；
     * - Short-term 低于门限（静音/极弱）或 Integrated 为 -inf（全被
     *   门限挡掉）→ 冻结：静音段不参与决策，增益不追噪声；
     * - 目标增益钳 ±[MAX_LOUDNESS_GAIN_DB]，且受真峰值天花板约束：
     *   applied ≤ -1 - TP（dBTP），抬增益不能把真峰值顶过 -1dBTP；
     * - 死区 [LOUDNESS_DEAD_ZONE_DB]：差不到 0.3dB 不动，防增益抖动；
     * - 限速：上升 ≤0.5dB/s、下降 ≤1dB/s（[dtSeconds] 为 tick 间隔），
     *   是歌间拉平不是压缩器，听不出泵动。
     */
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
