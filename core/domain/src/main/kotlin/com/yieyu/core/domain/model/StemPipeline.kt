package com.yieyu.core.domain.model

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.tanh

/**
 * 分轨推理管线纯逻辑：STFT 定版参数、小窗计划、交叉淡化、限幅、Wiener 掩码。
 * 推理与 IO 在 app 层；这里只放可单测的公式，参数口径见 STEM-SEPARATION.md。
 */
object StemPipeline {

    /** STFT 定版：44.1kHz、n_fft 4096、hop 1024、Hann 窗、center=false。 */
    const val SAMPLE_RATE: Int = 44_100
    const val N_FFT: Int = 4_096
    const val HOP: Int = 1_024

    /** 模型只吃前 1024 个 bin；掩码补零回 2049 个 bin（补 1025 个）再 ISTFT。 */
    const val BINS_KEPT: Int = 1_024
    const val BINS_FULL: Int = N_FFT / 2 + 1
    const val BINS_PADDED: Int = BINS_FULL - BINS_KEPT

    /** 小窗：512 帧一块（约 11.9s），相邻块重叠 64 帧 Hann 交叉淡化，步进 448 帧。 */
    const val CHUNK_FRAMES: Int = 512
    const val OVERLAP_FRAMES: Int = 64
    const val CHUNK_STEP_FRAMES: Int = CHUNK_FRAMES - OVERLAP_FRAMES

    /** 一块的时长秒数：512 × 1024 ÷ 44100 ≈ 11.889s。 */
    val chunkSeconds: Float = CHUNK_FRAMES * HOP.toFloat() / SAMPLE_RATE

    /** center=false 的帧数：不足一窗为 0，之后每多一个 hop 多一帧。 */
    fun frameCount(sampleCount: Int): Int =
        ((sampleCount - N_FFT + HOP) / HOP).coerceAtLeast(0)

    /** 该 bin 是否进模型（前 1024 个）；其余 bin 掩码补零。 */
    fun isKeptBin(bin: Int): Boolean = bin in 0 until BINS_KEPT

    /** 一块的帧区间：[startFrame] 起、[frameCount] 帧（尾块可不足 512，调用方补零）。 */
    data class Chunk(val startFrame: Int, val frameCount: Int)

    /**
     * 小窗计划：块首每 448 帧一个、相邻重叠恰 64 帧，覆盖全部帧且不留冗余尾块。
     * 块首上界取 totalFrames-64：再往后的块已被前一块完整覆盖。
     */
    fun chunkPlan(totalFrames: Int): List<Chunk> {
        val bound = maxOf(1, totalFrames - OVERLAP_FRAMES).takeIf { totalFrames > 0 } ?: 0
        return generateSequence(0) { it + CHUNK_STEP_FRAMES }
            .takeWhile { it < bound }
            .map { start -> Chunk(start, minOf(CHUNK_FRAMES, totalFrames - start)) }
            .toList()
    }

    /** 重叠区第 [position] 帧（0..63，越界钳制）后一块的 Hann 淡入权重。 */
    fun fadeInWeight(position: Int): Float {
        val i = position.coerceIn(0, OVERLAP_FRAMES - 1)
        return (0.5 * (1.0 - cos(PI * (i + 0.5) / OVERLAP_FRAMES))).toFloat()
    }

    /** 重叠区前一块的淡出权重，与淡入逐帧互补求和为 1。 */
    fun fadeOutWeight(position: Int): Float = 1f - fadeInWeight(position)

    /** 幅度非有限归零（Wiener 防 Inf/Inf）；采样只归零 NaN，±Inf 交钳制/tanh 落 ±1。 */
    private fun finiteOrZero(sample: Float): Float =
        sample.takeIf { it.isFinite() } ?: 0f

    private fun nanOrZero(sample: Float): Float =
        sample.takeUnless { it.isNaN() } ?: 0f

    /**
     * 硬限幅到 [-1,1]：云端实测口径（尖峰峰值 463 压到 1 后残差 -35.4dBFS、
     * SDR 恢复），管线默认用它，守卫测试钉住 463→1。
     */
    fun limitSample(sample: Float): Float =
        nanOrZero(sample).coerceIn(-1f, 1f)

    /** 软限幅 tanh：尖峰同样压到 ≤1，听感 A/B 候选，未真机验证前不作默认。 */
    fun softLimitSample(sample: Float): Float =
        tanh(nanOrZero(sample))

    /**
     * Wiener 掩码：own²/(own²+other²)，双轨掩码逐 bin 互补求和为 1。
     * 分子分母同加小量使双零（静音 bin）自然落到 0.5，不必分支。
     */
    fun wienerMask(ownMagnitude: Float, otherMagnitude: Float): Float {
        val own = finiteOrZero(ownMagnitude).coerceAtLeast(0f)
        val other = finiteOrZero(otherMagnitude).coerceAtLeast(0f)
        return (own * own + MASK_EPSILON) /
            (own * own + other * other + 2f * MASK_EPSILON)
    }

    private const val MASK_EPSILON: Float = 1e-12f
}
