package com.yieyu.core.domain.util

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 房间声学修正的纯逻辑（可单测）：对数扫频测量信号生成 +
 * 录音反卷积频响估计 + 校正曲线整形。
 *
 * 测量协议（[generateMeasurementSignal] 的时间结构）：
 *   [0.4s 静音（测噪声底）][6s 对数扫频 20Hz→20kHz][0.8s 尾巴静音]
 * 扬声器播放、手机麦克风录制后，[analyze] 用谱除法反卷积
 * H(f) = Y(f)·conj(X(f)) / (|X(f)|² + ε) 估计系统频响
 * （X = 参考扫频，Y = 录音；扬声器→房间→麦克风的延迟只影响
 * 相位、不影响幅度谱，所以不需要对齐延迟）。频响按 1/3 倍频程
 * 31 段（与 EQ31 内核同一组中心频率）做功率平均，校正曲线 =
 * 相对中频参考的反曲线，经平滑、极端频段衰减权重与限幅整形。
 *
 * 口径如实（界面必须同步标注）：
 * - 手机麦克风未经校准、扬声器与麦克风位置都会影响结果，
 *   这是**近似**修正，不是专业测量（无校准麦克风/无多次平均）；
 * - 20Hz 以下与 16kHz 以上手机扬声器/麦克风都不可靠，校正权重
 *   主动衰减到近零，不拿噪声生成假曲线；
 * - 测量无效（削波/太安静/信噪比差/录音太短）直接报错，
 *   绝不生成看似合理实则编造的曲线；
 * - 校正限幅：提升最多 +6dB、衰减最多 -12dB（压峰比填谷安全），
 *   叠加 EQ31 内核自带的 headroom 预衰减，防过度增益爆音。
 */
object RoomCorrection {

    /** ISO 266 三分之一倍频程中心频率（与 eq31.h 的 31 段逐值一致） */
    val BAND_FREQUENCIES_HZ: List<Float> = listOf(
        20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f,
        200f, 250f, 315f, 400f, 500f, 630f, 800f, 1000f, 1250f, 1600f,
        2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f, 10000f, 12500f,
        16000f, 20000f,
    )

    const val BAND_COUNT = 31

    /** 校正提升上限 dB（防爆音：填谷最容易把功放/扬声器推过载） */
    const val MAX_BOOST_DB = 6f

    /** 校正衰减下限 dB（压房间峰可以深一些，衰减本身不爆音） */
    const val MAX_CUT_DB = -12f

    /** 扫频电平（相对满幅）：留足余量防扬声器/麦克风削波，靠系统音量补响度 */
    const val SWEEP_AMPLITUDE = 0.25f

    /** 测量无效的最低信噪比 dB（扫频段 RMS 相对噪声底） */
    const val MIN_SNR_DB = 12f

    /** 录音峰值低于此 dBFS 判定太安静（扬声器没出声/音量太小/麦克风被挡） */
    const val MIN_PEAK_DB = -45f

    /** 削波样本占比上限：超过即判定测量无效（频响已被谐波污染） */
    const val MAX_CLIPPED_RATIO = 0.001f

    /**
     * 一次测量的信号规格。生成与分析必须用同一份规格，
     * 参考扫频由规格确定性再生，不需要把播放样本传回来。
     */
    data class SweepSpec(
        val sampleRate: Int = 44_100,
        val preSilenceSeconds: Float = 0.4f,
        val sweepSeconds: Float = 6.0f,
        val tailSeconds: Float = 0.8f,
        val startHz: Float = 20f,
        val endHz: Float = 20_000f,
        val amplitude: Float = SWEEP_AMPLITUDE,
    ) {
        /** 实际扫频终点：钳到 Nyquist 安全区内 */
        val effectiveEndHz: Float
            get() = minOf(endHz, sampleRate * 0.45f)

        val preSilenceFrames: Int
            get() = (preSilenceSeconds * sampleRate).roundToInt()
        val sweepFrames: Int
            get() = (sweepSeconds * sampleRate).roundToInt()
        val tailFrames: Int
            get() = (tailSeconds * sampleRate).roundToInt()
        val totalFrames: Int
            get() = preSilenceFrames + sweepFrames + tailFrames
        val totalSeconds: Float
            get() = totalFrames.toFloat() / sampleRate
    }

    /**
     * 生成测量信号（单声道 float，-1..1）：静音 + 对数扫频 + 静音。
     * 对数扫频每个倍频程停留时间相同，低频段能量足够测房间模式；
     * 扫频首尾 30ms 余弦淡入淡出防咔哒声污染录音。
     */
    fun generateMeasurementSignal(spec: SweepSpec = SweepSpec()): FloatArray {
        val out = FloatArray(spec.totalFrames)
        val f1 = spec.startHz.toDouble()
        val f2 = spec.effectiveEndHz.toDouble()
        val duration = spec.sweepSeconds.toDouble()
        val ratio = f2 / f1
        val logRatio = ln(ratio)
        val fadeFrames = (0.03f * spec.sampleRate).roundToInt().coerceAtLeast(1)
        val amplitude = if (spec.amplitude.isFinite()) {
            spec.amplitude.coerceIn(0.01f, 0.9f)
        } else {
            SWEEP_AMPLITUDE
        }
        for (n in 0 until spec.sweepFrames) {
            val t = n.toDouble() / spec.sampleRate
            // 对数扫频相位：φ(t) = 2π·f1·T/ln(f2/f1)·((f2/f1)^(t/T) - 1)
            val phase = 2.0 * PI * f1 * duration / logRatio *
                (ratio.pow(t / duration) - 1.0)
            var envelope = 1.0
            if (n < fadeFrames) {
                envelope = 0.5 - 0.5 * cos(PI * n / fadeFrames)
            } else if (n >= spec.sweepFrames - fadeFrames) {
                val remaining = spec.sweepFrames - 1 - n
                envelope = 0.5 - 0.5 * cos(PI * remaining / fadeFrames)
            }
            out[spec.preSilenceFrames + n] =
                (amplitude * envelope * sin(phase)).toFloat()
        }
        return out
    }

    /** 测量无效的原因（界面据此给具体引导，不笼统报「失败」） */
    enum class FailureReason {
        /** 录音比协议短（被打断/提前停止） */
        TOO_SHORT,

        /** 削波样本过多（音量太大或离扬声器太近） */
        CLIPPED,

        /** 峰值太低（扬声器没出声/音量太小/麦克风被挡） */
        TOO_QUIET,

        /** 信噪比不足（环境太吵） */
        LOW_SNR,
    }

    /** 一次测量的质量指标（成功失败都带，界面如实展示） */
    data class Metrics(
        val peakDb: Float,
        val noiseFloorDb: Float,
        val snrDb: Float,
        val clippedRatio: Float,
    )

    sealed interface AnalysisResult {
        val metrics: Metrics

        data class Success(
            /** 31 段实测频响 dB（相对值，未归一；中频参考见校正曲线） */
            val responseDb: List<Float>,
            /** 31 段校正增益 dB（已平滑/限幅，可直接下发房间 EQ） */
            val correctionDb: List<Float>,
            override val metrics: Metrics,
        ) : AnalysisResult

        data class Failure(
            val reason: FailureReason,
            override val metrics: Metrics,
        ) : AnalysisResult
    }

    /**
     * 分析一段录音（单声道 float -1..1，采样率须与 [spec] 一致）。
     * 在后台线程调用：FFT 尺寸约 2^19，耗时百毫秒级，不碰音频线程。
     * 录音比协议长时截到协议长度 + 0.5s（多录的尾巴不参与反卷积，
     * 免得停止录音的按键声污染频响）。
     */
    fun analyze(
        recorded: FloatArray,
        spec: SweepSpec = SweepSpec(),
    ): AnalysisResult {
        val rate = spec.sampleRate
        val minFrames = spec.preSilenceFrames +
            (spec.sweepFrames * 9 / 10)
        val usable = minOf(recorded.size, spec.totalFrames + rate / 2)

        var peak = 0f
        var clipped = 0
        for (i in 0 until usable) {
            val v = recorded[i]
            if (!v.isFinite()) continue
            val a = abs(v)
            if (a > peak) peak = a
            if (a >= 0.999f) clipped++
        }
        val peakDb = amplitudeToDb(peak)
        val clippedRatio = if (usable > 0) clipped.toFloat() / usable else 0f

        // 噪声底：协议前段静音的前 0.25s（扬声器延迟再大也不会提前出声）
        val noiseFrames = minOf(usable, rate / 4)
        val noiseFloorDb = amplitudeToDb(rms(recorded, 0, noiseFrames))
        // 扫频段电平：协议扫频中段 RMS（避开首尾淡变与延迟不确定区）
        val sweepStart = spec.preSilenceFrames + spec.sweepFrames / 5
        val sweepEnd = minOf(
            usable,
            spec.preSilenceFrames + spec.sweepFrames * 4 / 5,
        )
        val sweepRmsDb = if (sweepEnd > sweepStart) {
            amplitudeToDb(rms(recorded, sweepStart, sweepEnd))
        } else {
            -120f
        }
        val metrics = Metrics(
            peakDb = peakDb,
            noiseFloorDb = noiseFloorDb,
            snrDb = sweepRmsDb - noiseFloorDb,
            clippedRatio = clippedRatio,
        )

        if (recorded.size < minFrames) {
            return AnalysisResult.Failure(FailureReason.TOO_SHORT, metrics)
        }
        if (clippedRatio > MAX_CLIPPED_RATIO) {
            return AnalysisResult.Failure(FailureReason.CLIPPED, metrics)
        }
        if (peakDb < MIN_PEAK_DB) {
            return AnalysisResult.Failure(FailureReason.TOO_QUIET, metrics)
        }
        if (metrics.snrDb < MIN_SNR_DB) {
            return AnalysisResult.Failure(FailureReason.LOW_SNR, metrics)
        }

        val responseDb = estimateResponseDb(recorded, usable, spec)
        return AnalysisResult.Success(
            responseDb = responseDb,
            correctionDb = correctionFromResponse(responseDb),
            metrics = metrics,
        )
    }

    /**
     * 谱除法反卷积 → 31 段频响（dB，相对值）。
     * ε 正则化取参考谱最大功率的 1e-7：扫频带内 |X|² 最小处
     * （高频端）仍远大于 ε，不扭曲频响；带外 bin 不参与分段平均。
     */
    private fun estimateResponseDb(
        recorded: FloatArray,
        usable: Int,
        spec: SweepSpec,
    ): List<Float> {
        val reference = generateMeasurementSignal(spec)
        var size = 1
        while (size < maxOf(usable, reference.size)) size = size shl 1

        val xRe = DoubleArray(size)
        val xIm = DoubleArray(size)
        val yRe = DoubleArray(size)
        val yIm = DoubleArray(size)
        for (i in reference.indices) xRe[i] = reference[i].toDouble()
        for (i in 0 until usable) {
            val v = recorded[i]
            yRe[i] = if (v.isFinite()) v.toDouble() else 0.0
        }
        fft(xRe, xIm)
        fft(yRe, yIm)

        var maxPower = 0.0
        for (k in 0..size / 2) {
            val power = xRe[k] * xRe[k] + xIm[k] * xIm[k]
            if (power > maxPower) maxPower = power
        }
        val epsilon = maxPower * 1e-7

        // |H(k)|² = |Y|²·|X|² / (|X|²+ε)² —— 只需幅度，不必算复数除法
        val binHz = spec.sampleRate.toDouble() / size
        val bandEdge = 2.0.pow(1.0 / 6.0) // 1/3 倍频程半宽
        return BAND_FREQUENCIES_HZ.map { center ->
            val low = maxOf(center / bandEdge, spec.startHz.toDouble())
            val high = minOf(
                center * bandEdge,
                spec.effectiveEndHz.toDouble(),
            )
            val kStart = maxOf(1, (low / binHz).roundToInt())
            val kEnd = minOf(size / 2, (high / binHz).roundToInt())
            if (kEnd < kStart) {
                0f
            } else {
                var sum = 0.0
                for (k in kStart..kEnd) {
                    val xPower = xRe[k] * xRe[k] + xIm[k] * xIm[k]
                    val yPower = yRe[k] * yRe[k] + yIm[k] * yIm[k]
                    val denom = xPower + epsilon
                    sum += yPower * xPower / (denom * denom)
                }
                val meanPower = sum / (kEnd - kStart + 1)
                (10.0 * log10(meanPower + 1e-18)).toFloat()
            }
        }
    }

    /**
     * 频响 → 校正曲线（纯函数）：
     * 1. 参考电平 = 100Hz..4kHz 各段中位数（中频最可信，
     *    不被低频房间峰或高频滚降带偏）；
     * 2. 原始校正 = -(频响 - 参考)；
     * 3. 三点平滑 [0.25, 0.5, 0.25]：房间峰谷窄而深，
     *    逐段全额反打只会在相邻位置制造新峰谷；
     * 4. 极端频段权重衰减（见 [bandWeight]）；
     * 5. 限幅 +6/-12dB。
     * 输入段数不对或含非有限值时回全 0（平坦），不编造曲线。
     */
    fun correctionFromResponse(responseDb: List<Float>): List<Float> {
        if (responseDb.size != BAND_COUNT ||
            responseDb.any { !it.isFinite() }
        ) {
            return List(BAND_COUNT) { 0f }
        }
        val midBands = responseDb.filterIndexed { index, _ ->
            BAND_FREQUENCIES_HZ[index] in 100f..4000f
        }.sorted()
        val reference = if (midBands.isEmpty()) {
            0f
        } else {
            midBands[midBands.size / 2]
        }
        val raw = responseDb.map { -(it - reference) }
        return List(BAND_COUNT) { index ->
            val prev = raw.getOrElse(index - 1) { raw[index] }
            val next = raw.getOrElse(index + 1) { raw[index] }
            val smoothed = 0.25f * prev + 0.5f * raw[index] + 0.25f * next
            (smoothed * bandWeight(index)).coerceIn(MAX_CUT_DB, MAX_BOOST_DB)
        }
    }

    /**
     * 各段校正权重：手机扬声器 50Hz 以下几乎不出声、麦克风
     * 16kHz 以上响应陡降，这两端测到的多半是噪声与滚降，
     * 全额校正只会把增益浪费在听不见/测不准的地方。
     */
    private fun bandWeight(index: Int): Float =
        when (BAND_FREQUENCIES_HZ[index]) {
            20f, 25f -> 0f
            31.5f -> 0.3f
            40f -> 0.6f
            50f -> 0.85f
            16000f -> 0.5f
            20000f -> 0.2f
            else -> 1f
        }

    private fun rms(samples: FloatArray, from: Int, until: Int): Float {
        if (until <= from) return 0f
        var sum = 0.0
        var count = 0
        for (i in from until minOf(until, samples.size)) {
            val v = samples[i]
            if (v.isFinite()) {
                sum += v.toDouble() * v
                count++
            }
        }
        return if (count == 0) 0f else sqrt(sum / count).toFloat()
    }

    private fun amplitudeToDb(amplitude: Float): Float =
        if (amplitude.isFinite() && amplitude > 0f) {
            (20.0 * log10(amplitude.toDouble())).toFloat()
        } else {
            -120f
        }

    /** 迭代基-2 FFT（原地，double 精度；size 须为 2 的幂） */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                var tmp = re[i]; re[i] = re[j]; re[j] = tmp
                tmp = im[i]; im[i] = im[j]; im[j] = tmp
            }
        }
        var length = 2
        while (length <= n) {
            val angle = -2.0 * PI / length
            val wRe = cos(angle)
            val wIm = sin(angle)
            val half = length / 2
            var i = 0
            while (i < n) {
                var curRe = 1.0
                var curIm = 0.0
                for (k in 0 until half) {
                    val even = i + k
                    val odd = even + half
                    val oddRe = re[odd] * curRe - im[odd] * curIm
                    val oddIm = re[odd] * curIm + im[odd] * curRe
                    re[odd] = re[even] - oddRe
                    im[odd] = im[even] - oddIm
                    re[even] += oddRe
                    im[even] += oddIm
                    val nextRe = curRe * wRe - curIm * wIm
                    curIm = curRe * wIm + curIm * wRe
                    curRe = nextRe
                }
                i += length
            }
            length = length shl 1
        }
    }
}
