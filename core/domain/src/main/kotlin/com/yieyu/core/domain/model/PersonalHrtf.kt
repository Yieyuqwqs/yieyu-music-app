package com.yieyu.core.domain.model

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/**
 * 个人 HRTF（参数化近似）的身体参数。
 *
 * 如实标注：这是**参数模型**，不是实测 HRTF——没有在消声室用探针
 * 麦克风量过你的耳朵，也没有 Steam Audio 那条真 HRTF 卷积链
 * （SDK 未链入、如实不可用，见 NOTICE-steamaudio.txt）。
 * 它做的是把文献里稳定的统计规律参数化：头围 → ITD（Woodworth
 * 球头模型）与头影低通，耳高 → 耳廓凹陷频率（反比），耳宽 →
 * 凹陷深度。量一下自己的头围/耳廓填进来，双耳线索的尺度就从
 * 「平均人」变成「接近你」；A/B 开关可与通用参数即时对比。
 */
data class PersonalHrtfProfile(
    /** 头围 cm（眉弓上方绕头一周），成人常见 54–60 */
    val headCircumferenceCm: Float = GENERIC_HEAD_CIRCUMFERENCE_CM,
    /** 耳高 mm（耳廓最高点到耳垂最低点），成人常见 58–72 */
    val earHeightMm: Float = GENERIC_EAR_HEIGHT_MM,
    /** 耳宽 mm（耳廓最宽处），成人常见 28–38 */
    val earWidthMm: Float = GENERIC_EAR_WIDTH_MM,
) {
    fun normalized(): PersonalHrtfProfile = PersonalHrtfProfile(
        headCircumferenceCm = finiteOr(
            headCircumferenceCm, GENERIC_HEAD_CIRCUMFERENCE_CM,
        ).coerceIn(MIN_HEAD_CIRCUMFERENCE_CM, MAX_HEAD_CIRCUMFERENCE_CM),
        earHeightMm = finiteOr(earHeightMm, GENERIC_EAR_HEIGHT_MM)
            .coerceIn(MIN_EAR_HEIGHT_MM, MAX_EAR_HEIGHT_MM),
        earWidthMm = finiteOr(earWidthMm, GENERIC_EAR_WIDTH_MM)
            .coerceIn(MIN_EAR_WIDTH_MM, MAX_EAR_WIDTH_MM),
    )

    val isGeneric: Boolean
        get() = normalized() == GENERIC

    companion object {
        const val GENERIC_HEAD_CIRCUMFERENCE_CM = 57f
        const val GENERIC_EAR_HEIGHT_MM = 65f
        const val GENERIC_EAR_WIDTH_MM = 32f
        const val MIN_HEAD_CIRCUMFERENCE_CM = 50f
        const val MAX_HEAD_CIRCUMFERENCE_CM = 65f
        const val MIN_EAR_HEIGHT_MM = 52f
        const val MAX_EAR_HEIGHT_MM = 78f
        const val MIN_EAR_WIDTH_MM = 24f
        const val MAX_EAR_WIDTH_MM = 42f

        /** 通用（平均人）参数：A/B 对比的 B 侧 */
        val GENERIC = PersonalHrtfProfile()

        /** 预设档位：量不准时先选个接近的，再用滑杆微调 */
        val PRESETS: List<Pair<String, PersonalHrtfProfile>> = listOf(
            "小头小耳" to PersonalHrtfProfile(54f, 60f, 29f),
            "通用" to GENERIC,
            "大头大耳" to PersonalHrtfProfile(60f, 70f, 35f),
        )

        private fun finiteOr(value: Float, fallback: Float): Float =
            if (value.isFinite()) value else fallback
    }
}

/**
 * 参数化双耳模型纯数学：身体参数 + 声源相对方位 → ITD / 头影 / 耳廓滤波。
 * 方位约定与 [HeadTrackingLogic] 一致：0 正前、+ 右、±π 脑后。
 */
object PersonalHrtfLogic {

    /** 声速 m/s（20°C） */
    const val SPEED_OF_SOUND_MPS = 343f

    /** 球头半径 m：头围当作大圆周长 */
    fun headRadiusM(profile: PersonalHrtfProfile): Float =
        profile.normalized().headCircumferenceCm / 100f / (2f * PI.toFloat())

    /**
     * Woodworth 球头模型 ITD（毫秒，带符号）：正 = 声源在右、左耳晚到。
     * 前半球 ITD = (a/c)(θ + sinθ)；后半球绕头路径变短，
     * ITD = (a/c)((π−|θ|) + sin|θ|)，正后方回到 0。
     * 头围越大 ITD 单调越大——这正是「个人化」的第一条线索。
     */
    fun itdMs(profile: PersonalHrtfProfile, azimuthRad: Float): Float {
        if (!azimuthRad.isFinite()) return 0f
        val theta = HeadTrackingLogic.wrapPi(azimuthRad)
        val magnitude = abs(theta)
        val path = if (magnitude <= PI / 2) {
            magnitude + sin(magnitude)
        } else {
            (PI.toFloat() - magnitude) + sin(magnitude)
        }
        val sign = if (theta < 0f) -1f else 1f
        return sign * headRadiusM(profile) / SPEED_OF_SOUND_MPS * path * 1000f
    }

    /**
     * 耳廓第一凹陷频率 Hz：耳廓是四分之一波长谐振腔的反面——
     * 耳越大凹陷越低，f ∝ 1/耳高。常数按通用耳高 65mm → 6.5kHz
     * （文献里成人第一凹陷常见 6–8kHz）标定，属模型标定非实测。
     */
    fun pinnaNotchHz(profile: PersonalHrtfProfile): Float =
        NOTCH_CONSTANT / profile.normalized().earHeightMm

    /** 第二凹陷 ≈ 第一凹陷 ×1.55，封顶 14kHz（再高多数耳机/听力已不敏感） */
    fun pinnaSecondNotchHz(profile: PersonalHrtfProfile): Float =
        (pinnaNotchHz(profile) * 1.55f).coerceAtMost(14_000f)

    /** 耳廓凹陷深度 dB：耳越宽耳甲腔越大、凹陷越深（6–14dB 线性映射） */
    fun pinnaNotchDepthDb(profile: PersonalHrtfProfile): Float {
        val width = profile.normalized().earWidthMm
        val t = (width - PersonalHrtfProfile.MIN_EAR_WIDTH_MM) /
            (PersonalHrtfProfile.MAX_EAR_WIDTH_MM - PersonalHrtfProfile.MIN_EAR_WIDTH_MM)
        return 6f + 8f * t.coerceIn(0f, 1f)
    }

    /**
     * 头影一阶低通系数 alpha（1 = 全开）：远耳高频被头挡住，
     * 头越大、方位越侧，截止越低。近耳恒全开（不给直达声染色）。
     * [earIsLeft] 与方位同侧 = 近耳。
     */
    fun headShadowAlpha(
        profile: PersonalHrtfProfile,
        azimuthRad: Float,
        earIsLeft: Boolean,
        sampleRate: Int,
    ): Float {
        if (!azimuthRad.isFinite() || sampleRate <= 0) return 1f
        val sinAz = sin(HeadTrackingLogic.wrapPi(azimuthRad))
        // 远耳程度：声源在右时左耳最远（1），正前/正后为 0
        val farAmount = if (earIsLeft) maxOf(0f, sinAz) else maxOf(0f, -sinAz)
        if (farAmount <= 0f) return 1f
        val radiusScale = headRadiusM(profile) / headRadiusM(PersonalHrtfProfile.GENERIC)
        val cutoffHz = 18_000f / (1f + 2.2f * radiusScale * farAmount.pow(1.5f))
        return (1f - exp(-2f * PI.toFloat() * cutoffHz / sampleRate)).coerceIn(0.01f, 1f)
    }

    /** RBJ peaking 双二阶系数（b0,b1,b2,a1,a2，a0 已归一） */
    fun peakingCoeffs(
        frequencyHz: Float,
        gainDb: Float,
        q: Float,
        sampleRate: Int,
    ): FloatArray {
        if (sampleRate <= 0 || !frequencyHz.isFinite() || !gainDb.isFinite()) {
            return floatArrayOf(1f, 0f, 0f, 0f, 0f)
        }
        val f = frequencyHz.coerceIn(100f, sampleRate * 0.45f)
        val a = 10f.pow(gainDb / 40f)
        val omega = 2f * PI.toFloat() * f / sampleRate
        val alpha = sin(omega) / (2f * q.coerceIn(0.3f, 8f))
        val cosOmega = cos(omega)
        val b0 = 1f + alpha * a
        val b1 = -2f * cosOmega
        val b2 = 1f - alpha * a
        val a0 = 1f + alpha / a
        val a1 = -2f * cosOmega
        val a2 = 1f - alpha / a
        return floatArrayOf(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }

    private const val NOTCH_CONSTANT = 422_500f // 65mm × 6500Hz
}

/**
 * 个人 HRTF 双耳 DSP 内核（纯 Kotlin，交错立体声 Float 原地处理，
 * JVM 单测可验；Media3 处理器只做 PCM16 编解码）。
 *
 * 每耳链：分数延时（Woodworth ITD，远耳晚到）→ 头影一阶低通 →
 * 耳廓滤波组（存在感隆起 + 两道凹陷 peaking）。参数（方位/档案）
 * 变化时系数逐块插值、延时逐采样平滑，转头/拖滑杆无拉链声。
 * [enabled] = false 时 [process] 逐样本原样不动（上层据此字节直通）；
 * 开着但档案是通用参数时仍套用通用模型（界面如实标注，非直通）。
 * 输出整体 ×[MAKEUP_GAIN] 给隆起留余量，增益契约：恒正有限。
 */
class PersonalHrtfDsp(private val sampleRate: Int) {

    @Volatile
    var enabled: Boolean = false
        private set

    // 目标参数（任意线程写）与音频线程平滑中的当前值
    @Volatile
    private var targetProfile: PersonalHrtfProfile = PersonalHrtfProfile.GENERIC

    @Volatile
    private var targetAzimuthRad: Float = 0f

    private var currentDelayLeftSamples = 0f
    private var currentDelayRightSamples = 0f
    private var currentAlphaLeft = 1f
    private var currentAlphaRight = 1f

    // 每耳 3 组双二阶：[隆起, 凹陷1, 凹陷2]，系数当前值逐块向目标靠
    private val coeffsLeft = Array(BIQUADS_PER_EAR) { identityCoeffs() }
    private val coeffsRight = Array(BIQUADS_PER_EAR) { identityCoeffs() }
    private var targetCoeffs: Array<FloatArray> =
        Array(BIQUADS_PER_EAR) { identityCoeffs() }

    // 双二阶状态（Direct Form I）：每耳每组 x1,x2,y1,y2
    private val stateLeft = FloatArray(BIQUADS_PER_EAR * 4)
    private val stateRight = FloatArray(BIQUADS_PER_EAR * 4)
    private var lpLeft = 0f
    private var lpRight = 0f

    // ITD 分数延时环形缓冲（每耳一条；上限覆盖 65cm 头围 ≈0.78ms@192k）
    private val ringLeft = FloatArray(RING_CAPACITY)
    private val ringRight = FloatArray(RING_CAPACITY)
    private var ringPos = 0

    fun setConfig(enabled: Boolean, profile: PersonalHrtfProfile, azimuthRad: Float) {
        this.enabled = enabled
        targetProfile = profile.normalized()
        targetAzimuthRad = if (azimuthRad.isFinite()) {
            HeadTrackingLogic.wrapPi(azimuthRad)
        } else {
            0f
        }
        targetCoeffs = earCoeffs(targetProfile)
    }

    fun reset() {
        ringLeft.fill(0f)
        ringRight.fill(0f)
        stateLeft.fill(0f)
        stateRight.fill(0f)
        lpLeft = 0f
        lpRight = 0f
        ringPos = 0
        currentDelayLeftSamples = 0f
        currentDelayRightSamples = 0f
        currentAlphaLeft = 1f
        currentAlphaRight = 1f
    }

    /**
     * 交错立体声原地处理（[samples] 长度为偶数帧×2）。
     * 关时逐样本原样返回；非有限样本清零防污染滤波状态。
     */
    fun process(samples: FloatArray) = process(samples, samples.size / 2)

    /** 只处理前 [frameCount] 帧（缓冲复用时不碰尾部旧数据） */
    fun process(samples: FloatArray, frameCount: Int) {
        if (!enabled || sampleRate <= 0) return
        val profile = targetProfile
        val azimuth = targetAzimuthRad
        val itdSamples = PersonalHrtfLogic.itdMs(profile, azimuth) *
            sampleRate / 1000f
        val targetDelayLeft = maxOf(0f, itdSamples)
        val targetDelayRight = maxOf(0f, -itdSamples)
        val targetAlphaLeft = PersonalHrtfLogic.headShadowAlpha(
            profile, azimuth, earIsLeft = true, sampleRate,
        )
        val targetAlphaRight = PersonalHrtfLogic.headShadowAlpha(
            profile, azimuth, earIsLeft = false, sampleRate,
        )
        // 系数按时间常数插值（与块大小无关）：拖滑杆/A-B 切换不咔哒，
        // 约 150ms 基本到位；整段长块一次进来则直接到位不拖尾。
        val framesInBlock = frameCount.coerceIn(0, samples.size / 2)
        val coeffAlpha = 1f - exp(-framesInBlock / (sampleRate * 0.05f))
        for (i in 0 until BIQUADS_PER_EAR) {
            lerpCoeffs(coeffsLeft[i], targetCoeffs[i], coeffAlpha)
            lerpCoeffs(coeffsRight[i], targetCoeffs[i], coeffAlpha)
        }
        val smooth = 1f - exp(-1f / (sampleRate * 0.03f)) // 30ms，与空间定位同档
        var index = 0
        while (index + 1 < framesInBlock * 2) {
            currentDelayLeftSamples += smooth *
                (targetDelayLeft - currentDelayLeftSamples)
            currentDelayRightSamples += smooth *
                (targetDelayRight - currentDelayRightSamples)
            currentAlphaLeft += smooth * (targetAlphaLeft - currentAlphaLeft)
            currentAlphaRight += smooth * (targetAlphaRight - currentAlphaRight)

            val rawLeft = finiteOrZero(samples[index])
            val rawRight = finiteOrZero(samples[index + 1])
            ringLeft[ringPos] = rawLeft
            ringRight[ringPos] = rawRight
            val delayedLeft = readRing(ringLeft, currentDelayLeftSamples)
            val delayedRight = readRing(ringRight, currentDelayRightSamples)
            ringPos = (ringPos + 1) % RING_CAPACITY

            lpLeft += currentAlphaLeft * (delayedLeft - lpLeft)
            lpRight += currentAlphaRight * (delayedRight - lpRight)

            samples[index] = runBiquads(coeffsLeft, stateLeft, lpLeft) * MAKEUP_GAIN
            samples[index + 1] =
                runBiquads(coeffsRight, stateRight, lpRight) * MAKEUP_GAIN
            index += 2
        }
    }

    /** 一只耳的耳廓滤波组系数（双耳同组：耳廓参数按双耳平均量取） */
    private fun earCoeffs(profile: PersonalHrtfProfile): Array<FloatArray> {
        val notchHz = PersonalHrtfLogic.pinnaNotchHz(profile)
        val depthDb = PersonalHrtfLogic.pinnaNotchDepthDb(profile)
        return arrayOf(
            // 耳甲腔存在感隆起：凹陷下方约 0.62 倍频，+2dB 宽峰
            PersonalHrtfLogic.peakingCoeffs(notchHz * 0.62f, 2f, 1.1f, sampleRate),
            PersonalHrtfLogic.peakingCoeffs(notchHz, -depthDb, 2.6f, sampleRate),
            PersonalHrtfLogic.peakingCoeffs(
                PersonalHrtfLogic.pinnaSecondNotchHz(profile),
                -depthDb * 0.6f,
                3f,
                sampleRate,
            ),
        )
    }

    private fun runBiquads(
        coeffs: Array<FloatArray>,
        state: FloatArray,
        input: Float,
    ): Float {
        var value = input
        for (i in 0 until BIQUADS_PER_EAR) {
            val c = coeffs[i]
            val base = i * 4
            val out = c[0] * value + c[1] * state[base] + c[2] * state[base + 1] -
                c[3] * state[base + 2] - c[4] * state[base + 3]
            state[base + 1] = state[base]
            state[base] = value
            state[base + 3] = state[base + 2]
            state[base + 2] = if (out.isFinite()) out else 0f
            value = state[base + 2]
        }
        return value
    }

    private fun readRing(ring: FloatArray, delaySamples: Float): Float {
        val delay = delaySamples.coerceIn(0f, (RING_CAPACITY - 2).toFloat())
        var pos = ringPos - delay
        while (pos < 0f) pos += RING_CAPACITY
        val first = pos.toInt() % RING_CAPACITY
        val second = (first + 1) % RING_CAPACITY
        val frac = pos - kotlin.math.floor(pos)
        return ring[first] + (ring[second] - ring[first]) * frac
    }

    private fun lerpCoeffs(current: FloatArray, target: FloatArray, alpha: Float) {
        for (i in current.indices) {
            current[i] += alpha * (target[i] - current[i])
        }
    }

    private fun finiteOrZero(value: Float): Float = if (value.isFinite()) value else 0f

    companion object {
        /** 整体余量增益（恒正有限，满足增益契约） */
        const val MAKEUP_GAIN = 0.9f
        private const val BIQUADS_PER_EAR = 3
        private const val RING_CAPACITY = 512

        private fun identityCoeffs(): FloatArray = floatArrayOf(1f, 0f, 0f, 0f, 0f)
    }
}
