package com.yieyu.core.domain.model

import kotlin.math.sqrt

/** 敲击切歌灵敏度：数值是线性加速度峰值门槛（m/s²），越低越灵敏 */
enum class TapSensitivity(val label: String, val threshold: Float) {
    LOW("低", 10f),
    MEDIUM("中", 7f),
    HIGH("高", 5f),
}

/**
 * 双敲检测（纯状态机，喂加速度计原始值，含重力）。
 *
 * 为什么不是「峰值超门槛两次就切」：走路时每一步都是一个峰，
 * 放桌子、掏口袋也都有峰。敲击的物理形态与它们不同，这里逐项用上：
 *
 * 1. **敲前必须安静**：第一敲之前约 0.9 秒内不能有明显运动
 *    （走路/手持晃动时这条恒不成立，整段抑制）；
 * 2. **峰必须短**：敲击冲量在 ~160ms 内回落到门槛以下，
 *    走路的正弦式摆动、持续推挤的峰都宽得多，直接作废并抑制到安静为止；
 * 3. **两敲之间必须回落到近乎静止**（谷值 < 门槛 45%），
 *    连续震动（车载颠簸、桌面震动）过不了；
 * 4. **两敲方向一致、力度相近**（方向余弦 ≥ 0.35，第二敲 0.5–2.2 倍），
 *    放下手机的单次顿挫 + 弱回弹过不了；
 * 5. **间隔 180–500ms**：回弹通常 <180ms，慢动作两次碰到不算双敲；
 * 6. 触发后 900ms 冷却，三敲不会连切两首。
 *
 * 重力用一阶低通估计后相减，手机什么姿势放都不影响；
 * 采样节拍不假设固定，全部用传入时间戳算。
 */
class TapSkipDetector(sensitivity: TapSensitivity = TapSensitivity.MEDIUM) {

    var sensitivity: TapSensitivity = sensitivity
        set(value) {
            field = value
            reset()
        }

    // 重力估计（低通）
    private var gravityX = 0f
    private var gravityY = 0f
    private var gravityZ = 0f
    private var gravityReady = false
    private var lastSampleMs: Long? = null

    /** 近 ~1.5 秒的线性加速度幅值历史（敲前安静判定用），有界小表 */
    private val history = ArrayDeque<Pair<Long, Float>>()

    // 当前峰的跟踪
    private var peakStartMs: Long? = null
    private var peakMaxMs = 0L
    private var peakMaxMag = 0f
    private var peakVecX = 0f
    private var peakVecY = 0f
    private var peakVecZ = 0f

    /** 宽峰/持续运动后的抑制：幅值回落并安静一段时间前不认新峰 */
    private var suppressedUntilMs = 0L

    // 第一敲候选
    private var candidatePeakMs: Long? = null
    private var candidateMag = 0f
    private var candidateVecX = 0f
    private var candidateVecY = 0f
    private var candidateVecZ = 0f

    /** 两敲之间的谷值（第一敲结束后跟踪的最小幅值） */
    private var valleyMag = Float.MAX_VALUE

    private var cooldownUntilMs = 0L

    fun reset() {
        gravityReady = false
        lastSampleMs = null
        history.clear()
        peakStartMs = null
        suppressedUntilMs = 0L
        candidatePeakMs = null
        valleyMag = Float.MAX_VALUE
        cooldownUntilMs = 0L
    }

    /**
     * 喂一个加速度采样（原始值，含重力，单位 m/s²）。
     * 返回 true 表示刚确认一次双敲（调用方切歌）。
     */
    fun onSample(nowMs: Long, x: Float, y: Float, z: Float): Boolean {
        if (!x.isFinite() || !y.isFinite() || !z.isFinite()) return false
        if (!gravityReady) {
            gravityX = x; gravityY = y; gravityZ = z
            gravityReady = true
            lastSampleMs = nowMs
            return false
        }
        val dtMs = (nowMs - (lastSampleMs ?: nowMs)).coerceIn(1L, 200L)
        lastSampleMs = nowMs

        val lx = x - gravityX
        val ly = y - gravityY
        val lz = z - gravityZ
        val mag = sqrt(lx * lx + ly * ly + lz * lz)

        // 重力低通在算完线性分量之后再更新：敲击冲量别被重力估计吃掉。
        // 时间常数 ~300ms，姿势变化跟得上，单次敲击只漏进去一点。
        val alpha = dtMs.toFloat() / (dtMs + GRAVITY_TAU_MS)
        gravityX += alpha * (x - gravityX)
        gravityY += alpha * (y - gravityY)
        gravityZ += alpha * (z - gravityZ)

        history.addLast(nowMs to mag)
        while (history.isNotEmpty() && nowMs - history.first().first > HISTORY_MS) {
            history.removeFirst()
        }

        val threshold = sensitivity.threshold
        val quietLevel = threshold * QUIET_RATIO

        // 候选过期：等太久的「第一敲」不算数
        val candidateAt = candidatePeakMs
        if (candidateAt != null && nowMs - candidateAt > MAX_INTERVAL_MS + MAX_PEAK_MS) {
            candidatePeakMs = null
            valleyMag = Float.MAX_VALUE
        }
        if (candidatePeakMs != null && peakStartMs == null && mag < valleyMag) {
            valleyMag = mag
        }

        val peakStart = peakStartMs
        if (peakStart == null) {
            if (mag >= threshold && nowMs >= suppressedUntilMs && nowMs >= cooldownUntilMs) {
                peakStartMs = nowMs
                peakMaxMs = nowMs
                peakMaxMag = mag
                peakVecX = lx; peakVecY = ly; peakVecZ = lz
            }
            return false
        }

        // 峰进行中：跟踪峰值
        if (mag > peakMaxMag) {
            peakMaxMag = mag
            peakMaxMs = nowMs
            peakVecX = lx; peakVecY = ly; peakVecZ = lz
        }
        val peakAge = nowMs - peakStart
        if (peakAge > MAX_PEAK_MS && mag >= quietLevel) {
            // 宽峰 = 走路摆动/持续推挤，不是敲击：作废并抑制到安静
            peakStartMs = null
            candidatePeakMs = null
            valleyMag = Float.MAX_VALUE
            suppressedUntilMs = nowMs + SUPPRESS_MS
            return false
        }
        if (mag >= quietLevel) return false

        // 峰结束（回落到近乎静止）
        peakStartMs = null
        if (peakMaxMag > MAX_TAP_MAG) {
            // 砸/摔量级的冲量不认，顺带抑制一会儿
            candidatePeakMs = null
            valleyMag = Float.MAX_VALUE
            suppressedUntilMs = nowMs + SUPPRESS_MS
            return false
        }
        return onPeakEnded(nowMs)
    }

    private fun onPeakEnded(nowMs: Long): Boolean {
        val threshold = sensitivity.threshold
        val candidateAt = candidatePeakMs
        if (candidateAt == null) {
            // 第一敲：敲前必须安静（走路时恒不成立）
            if (!wasQuietBefore(peakStartOfCurrentPeak())) return false
            candidatePeakMs = peakMaxMs
            candidateMag = peakMaxMag
            candidateVecX = peakVecX
            candidateVecY = peakVecY
            candidateVecZ = peakVecZ
            valleyMag = Float.MAX_VALUE
            return false
        }

        // 第二敲：逐项核对双敲形态，任一不符就把这一敲降为新的第一敲候选
        val interval = peakMaxMs - candidateAt
        val ratio = peakMaxMag / candidateMag
        val cosine = directionCosine(
            candidateVecX, candidateVecY, candidateVecZ,
            peakVecX, peakVecY, peakVecZ,
        )
        val isDoubleTap = interval in MIN_INTERVAL_MS..MAX_INTERVAL_MS &&
            ratio in MIN_SECOND_RATIO..MAX_SECOND_RATIO &&
            cosine >= MIN_DIRECTION_COSINE &&
            valleyMag < threshold * QUIET_RATIO
        if (!isDoubleTap) {
            // 这一敲本身形态合格（短峰），留作下一轮的第一敲；
            // 但它敲前并不安静时不留（持续运动里别攒候选）
            if (wasQuietBefore(peakStartOfCurrentPeak())) {
                candidatePeakMs = peakMaxMs
                candidateMag = peakMaxMag
                candidateVecX = peakVecX
                candidateVecY = peakVecY
                candidateVecZ = peakVecZ
                valleyMag = Float.MAX_VALUE
            } else {
                candidatePeakMs = null
                valleyMag = Float.MAX_VALUE
            }
            return false
        }

        candidatePeakMs = null
        valleyMag = Float.MAX_VALUE
        cooldownUntilMs = nowMs + COOLDOWN_MS
        return true
    }

    /** 当前峰的起始时刻近似：峰值时刻往回推半个峰宽上限足够做安静窗 */
    private fun peakStartOfCurrentPeak(): Long = peakMaxMs - MAX_PEAK_MS / 2

    /**
     * [peakStartMs] 之前约 0.9 秒是否安静：窗内幅值全在门槛 45% 以下，
     * 且历史要够长（刚开传感器时不认敲，先观察一会儿）。
     */
    private fun wasQuietBefore(peakStartMs: Long): Boolean {
        val quietLevel = sensitivity.threshold * QUIET_RATIO
        val windowStart = peakStartMs - QUIET_WINDOW_MS
        var coveredFrom = Long.MAX_VALUE
        for ((t, mag) in history) {
            if (t < windowStart) continue
            if (t >= peakStartMs - QUIET_GUARD_MS) break
            if (mag >= quietLevel) return false
            if (t < coveredFrom) coveredFrom = t
        }
        // 历史至少覆盖安静窗的一大半，否则「没数据」会被误判成「安静」
        return coveredFrom != Long.MAX_VALUE &&
            coveredFrom <= windowStart + QUIET_WINDOW_MS / 3
    }

    private fun directionCosine(
        ax: Float, ay: Float, az: Float,
        bx: Float, by: Float, bz: Float,
    ): Float {
        val aLen = sqrt(ax * ax + ay * ay + az * az)
        val bLen = sqrt(bx * bx + by * by + bz * bz)
        if (aLen <= 0f || bLen <= 0f) return 0f
        return (ax * bx + ay * by + az * bz) / (aLen * bLen)
    }

    companion object {
        /** 重力低通时间常数 */
        const val GRAVITY_TAU_MS = 300f

        /** 幅值历史保留时长 */
        const val HISTORY_MS = 1_600L

        /** 敲前安静窗 */
        const val QUIET_WINDOW_MS = 900L

        /** 安静窗与峰之间的保护带（峰的上升沿不算「敲前运动」） */
        const val QUIET_GUARD_MS = 60L

        /** 「安静/回落」的幅值比例（相对门槛） */
        const val QUIET_RATIO = 0.45f

        /** 敲击峰最大宽度：超过还没回落就是摆动/推挤 */
        const val MAX_PEAK_MS = 160L

        /** 双敲间隔窗 */
        const val MIN_INTERVAL_MS = 180L
        const val MAX_INTERVAL_MS = 500L

        /** 第二敲力度相对第一敲的范围 */
        const val MIN_SECOND_RATIO = 0.5f
        const val MAX_SECOND_RATIO = 2.2f

        /** 两敲方向余弦下限 */
        const val MIN_DIRECTION_COSINE = 0.35f

        /** 超过这个幅值是砸/摔，不是敲 */
        const val MAX_TAP_MAG = 35f

        /** 宽峰/砸击后的抑制时长 */
        const val SUPPRESS_MS = 700L

        /** 触发后冷却（三敲不连切） */
        const val COOLDOWN_MS = 900L
    }
}
