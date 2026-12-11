package com.yieyu.feature.player

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 全屏流体可视化的粒子场（纯逻辑，无 Compose 依赖，可单测）。
 *
 * 数据源是既有 spectrum tap（32 bins，约 20fps）；这里在帧间做
 * 平滑插值 + 粒子积分，画面以显示器刷新率（封顶 60fps）流动，
 * 不新增采样、不碰音频链。
 *
 * 内存/帧预算：粒子状态全部是固定大小 FloatArray，step() 零分配；
 * 粒子数按画质档封顶（省电档减半），绘制侧单 Canvas 逐颗画线，
 * 不建 Path 对象池之外的任何每帧对象。
 */
class FluidField(val particleCount: Int) {

    // 归一化坐标 [0,1)，绘制时乘画布尺寸；速度单位是「画布宽/秒」
    val x = FloatArray(particleCount)
    val y = FloatArray(particleCount)
    val prevX = FloatArray(particleCount)
    val prevY = FloatArray(particleCount)
    private val vx = FloatArray(particleCount)
    private val vy = FloatArray(particleCount)

    /** 每颗粒子绑定的频段下标（0..bins-1 的相对位置，bins 数变化也不失效） */
    private val bandFrac = FloatArray(particleCount)

    /** 平滑后的频谱（帧间插值用，避免 20fps 数据在 60fps 画面上跳格） */
    val smoothedBins = FloatArray(BIN_COUNT)

    /** 整体能量 0..1（低频加权），绘制侧驱动中心光晕 */
    var energy: Float = 0f
        private set

    /** 低频能量 0..1，鼓点冲击用 */
    var bass: Float = 0f
        private set

    private var timeSec: Float = 0f

    init {
        // 确定性伪随机初始化：同粒子数每次进页面布局一致，不逐帧乱跳
        var seed = SEED
        fun nextFrac(): Float {
            seed = seed * 1_103_515_245 + 12_345
            return (seed ushr 8 and 0xFFFF) / 65535f
        }
        for (i in 0 until particleCount) {
            x[i] = nextFrac()
            y[i] = nextFrac()
            prevX[i] = x[i]
            prevY[i] = y[i]
            bandFrac[i] = nextFrac()
        }
    }

    fun bandOf(index: Int): Float = bandFrac[index]

    /**
     * 推进一步。[dtSec] 是帧间隔（调用方封顶，卡顿回来不瞬移）；
     * [bins] 是最新频谱（长度任意，内部重采样到 [BIN_COUNT]）；
     * [pulse] 是节拍脉冲 0..1（鼓点时给粒子一个径向冲击）。
     */
    fun step(dtSec: Float, bins: FloatArray, pulse: Float) {
        val dt = dtSec.coerceIn(0f, MAX_DT_SEC)
        if (dt <= 0f) return
        timeSec += dt

        // 频谱平滑：攻击快、释放慢（鼓点跟得上，衰减不闪烁）
        var energySum = 0f
        var bassSum = 0f
        for (i in 0 until BIN_COUNT) {
            val target = sampleBins(bins, i)
            val current = smoothedBins[i]
            val rate = if (target > current) ATTACK_RATE else RELEASE_RATE
            val next = current + (target - current) * (1f - kotlin.math.exp(-rate * dt))
            smoothedBins[i] = next.coerceIn(0f, 1f)
            energySum += smoothedBins[i]
            if (i < BASS_BINS) bassSum += smoothedBins[i]
        }
        energy = (energySum / BIN_COUNT).coerceIn(0f, 1f)
        bass = (bassSum / BASS_BINS).coerceIn(0f, 1f)

        val pulseGain = pulse.coerceIn(0f, 1f)
        for (i in 0 until particleCount) {
            prevX[i] = x[i]
            prevY[i] = y[i]
            val bandValue = smoothedBins[
                (bandFrac[i] * (BIN_COUNT - 1)).toInt().coerceIn(0, BIN_COUNT - 1)
            ]
            // 流场：两个正弦涡旋叠加，方向随位置与时间缓慢旋转；
            // 频段能量决定这颗粒子被流场推动的强度（高频粒子更躁动）
            val angle = sin(x[i] * FLOW_SCALE + timeSec * 0.35f) * 1.6f +
                cos(y[i] * FLOW_SCALE - timeSec * 0.27f) * 1.6f +
                bandFrac[i] * 6.2831f
            val drive = BASE_DRIVE + bandValue * BAND_DRIVE + energy * ENERGY_DRIVE
            vx[i] += cos(angle) * drive * dt
            vy[i] += sin(angle) * drive * dt

            // 鼓点冲击：从中心向外推，脉冲越强推得越远
            if (pulseGain > 0.01f) {
                val dx = x[i] - 0.5f
                val dy = y[i] - 0.5f
                val dist = sqrt(dx * dx + dy * dy).coerceAtLeast(0.05f)
                val push = pulseGain * bass * PULSE_PUSH * dt / dist
                vx[i] += dx * push
                vy[i] += dy * push
            }

            // 阻尼 + 限速：粒子永远不会飞出画面失控
            val damping = kotlin.math.exp(-DAMPING_RATE * dt)
            vx[i] *= damping
            vy[i] *= damping
            val speed = sqrt(vx[i] * vx[i] + vy[i] * vy[i])
            if (speed > MAX_SPEED) {
                val scale = MAX_SPEED / speed
                vx[i] *= scale
                vy[i] *= scale
            }

            x[i] = wrap(x[i] + vx[i] * dt)
            y[i] = wrap(y[i] + vy[i] * dt)
            // 穿越边界时轨迹线会横贯全屏：把 prev 同步到新位置断开轨迹
            if (kotlin.math.abs(x[i] - prevX[i]) > 0.5f) prevX[i] = x[i]
            if (kotlin.math.abs(y[i] - prevY[i]) > 0.5f) prevY[i] = y[i]
        }
    }

    private fun sampleBins(bins: FloatArray, index: Int): Float {
        if (bins.isEmpty()) return 0f
        val pos = index.toFloat() / (BIN_COUNT - 1) * (bins.size - 1)
        val lo = pos.toInt().coerceIn(0, bins.size - 1)
        val hi = (lo + 1).coerceAtMost(bins.size - 1)
        val frac = pos - lo
        return (bins[lo] * (1f - frac) + bins[hi] * frac).coerceIn(0f, 1f)
    }

    private fun wrap(value: Float): Float {
        val wrapped = value - kotlin.math.floor(value)
        return if (wrapped < 0f) wrapped + 1f else wrapped
    }

    companion object {
        const val BIN_COUNT = 32
        private const val BASS_BINS = 6
        private const val SEED = 987_654_321

        /** 帧间隔封顶：切后台回来第一帧不让粒子瞬移 */
        const val MAX_DT_SEC = 0.05f
        private const val ATTACK_RATE = 18f
        private const val RELEASE_RATE = 5f
        private const val FLOW_SCALE = 5.2f
        private const val BASE_DRIVE = 0.015f
        private const val BAND_DRIVE = 0.55f
        private const val ENERGY_DRIVE = 0.25f
        private const val PULSE_PUSH = 0.10f
        private const val DAMPING_RATE = 1.4f
        private const val MAX_SPEED = 0.55f
    }
}

/**
 * 可视化画质档：帧率封顶与粒子数。
 * 省电模式/低电量自动降档（30fps + 粒子减半），不让可视化变成耗电大户。
 */
enum class FluidQuality(val particleCount: Int, val minFrameIntervalMs: Long) {
    FULL(particleCount = 260, minFrameIntervalMs = 16L),
    POWER_SAVER(particleCount = 120, minFrameIntervalMs = 33L),
    ;

    companion object {
        /** 低电量门槛（未充电时） */
        const val LOW_BATTERY_PERCENT = 20

        fun choose(
            powerSaveMode: Boolean,
            batteryPercent: Int,
            charging: Boolean,
        ): FluidQuality = if (
            powerSaveMode || (!charging && batteryPercent in 0 until LOW_BATTERY_PERCENT)
        ) {
            POWER_SAVER
        } else {
            FULL
        }

        /** 帧节流判定：距上一帧不足最小间隔就跳过本帧绘制 */
        fun shouldDrawFrame(
            quality: FluidQuality,
            lastFrameMs: Long,
            nowMs: Long,
        ): Boolean = lastFrameMs <= 0L ||
            nowMs - lastFrameMs >= quality.minFrameIntervalMs
    }
}
