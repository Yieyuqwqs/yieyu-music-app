package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/**
 * 会话式音频处理（C 侧实现，见 cpp/audio_session.cpp）。
 *
 * 为什么这么切：音频回调里做的事越少越安全。这条经验来自同作者的另一个项目
 * （Yieyu-music-lxsp 的 VisualizerTap）——它音频线程只往环形缓冲拷样本，
 * FFT 交给调用方线程做。
 *
 * 于是职责分成两半：
 * - 音频线程：[feed] 一次 JNI：可选增益 + 环形缓冲入队 + 统计；
 * - UI/播放器线程：[analyze] 一次 JNI：取最近一帧做 FFT + 分带。
 *
 * 缓冲区要求 direct（Media3 的音频缓冲本来就是 direct），
 * 这样 JNI 用 GetDirectBufferAddress 直接拿地址，没有数组拷贝。
 * 非 direct 时 [feed] 返回 null，调用方应回退到旧的拷贝实现。
 */
class NativeAudioSession(
    val sampleRate: Int,
    val channels: Int,
    fftSize: Int = NativeAudioBridge.FFT_SIZE,
    binCount: Int = NativeAudioBridge.BIN_COUNT,
) : Closeable {

    /** 单块统计，用来回答"播放器在喂数据吗、是静音吗" */
    data class BlockStats(
        val peak: Float,
        val rms: Float,
        val silent: Boolean,
        val samples: Int,
    )

    private var handle: Long = 0L

    /** HRTF 是否真的开着（不可用时保持 false，避免对着空气发朝向消息） */
    private var hrtfEnabled = false

    private val statsBuffer = FloatArray(4)

    val isReady: Boolean get() = handle != 0L

    init {
        if (NativeAudioBridge.isAvailable && sampleRate > 0 && channels > 0) {
            handle = nativeCreate(sampleRate, channels, fftSize, binCount)
        }
    }

    /**
     * 音频线程调用。
     *
     * [applyGain] = false 时 C 侧只做 memcpy，输出与输入逐字节一致。
     * 返回 null 表示"这条路不可用"（so 没加载 / 非 direct buffer / 会话没建起来），
     * 调用方必须回退，绝不能当作"处理成功但没数据"。
     */
    fun feed(
        input: ByteBuffer,
        inputOffset: Int,
        lengthBytes: Int,
        output: ByteBuffer?,
        outputOffset: Int,
        gain: Float,
        applyGain: Boolean,
    ): BlockStats? {
        if (handle == 0L) return null
        if (!input.isDirect) return null
        if (output != null && !output.isDirect) return null
        if (lengthBytes <= 0) return null
        val ok = nativeProcessBlock(
            handle,
            input,
            inputOffset,
            lengthBytes,
            output,
            outputOffset,
            gain,
            applyGain,
            statsBuffer,
        )
        if (!ok) return null
        return BlockStats(
            peak = statsBuffer[0],
            rms = statsBuffer[1],
            silent = statsBuffer[2] > 0.5f,
            samples = statsBuffer[3].toInt(),
        )
    }

    /**
     * 把 31 段 EQ 挂到会话上（P2-①）。
     *
     * enabled = false 时逐字节透传（C 侧只做 memcpy）。
     * 增益是 dB，长度不足 31 的部分按 0dB 处理。
     */
    fun setEq(enabled: Boolean, bands: Int = 31, gainsDb: FloatArray = FloatArray(31)) {
        if (handle == 0L) return
        nativeSetEq(handle, enabled, bands, gainsDb)
    }

    /**
     * 味精（模拟黑胶 / 胆机）。enabled = false 时完全旁路。
     */
    fun setVinyl(enabled: Boolean, amount: Float, tube: Boolean, noise: Boolean, wow: Boolean) {
        if (handle == 0L) return
        nativeSetVinyl(handle, enabled, amount, tube, noise, wow)
    }

    val isVinylEnabled: Boolean
        get() = handle != 0L && nativeVinylEnabled(handle)

    /**
     * 环绕声。
     * @param mode 0=关 1=声场 2=沉浸 3=旋转
     * @param amount 强度 0..1
     * @param speedHz 旋转速度 0.02..0.60（其它模式忽略）
     */
    fun setSurround(mode: Int, amount: Float, speedHz: Float) {
        if (handle != 0L) nativeSetSurround(handle, mode, amount, speedHz)
    }

    /** 当前环绕模式（0 = 关），给自检报告用 */
    val surroundMode: Int
        get() = if (handle == 0L) 0 else nativeSurroundMode(handle)

    /**
     * 混响：preset 0=关 1=电话 2=教室 3=大厅 4=电影院 5=卫生间。
     * 装了 IR 时走真实卷积，没装就回退算法混响。
     */
    fun setReverb(preset: Int, wet: Float) {
        if (handle != 0L) nativeSetReverb(handle, preset, wet)
    }

    /** 当前混响预设（0 = 关） */
    /**
     * 干/湿双音量：对应老项目的「原声音量 / 效果音量」。
     * wetGain 允许超过 1（上限 2.4 = 240%），卷积按 -58dBFS 归一化后本身偏轻。
     */
    fun setReverbMix(dry: Float, wetGain: Float) {
        if (handle != 0L) nativeSetReverbMix(handle, dry, wetGain)
    }

    val reverbPreset: Int
        get() = if (handle == 0L) 0 else nativeReverbPreset(handle)

    /**
     * 装载脉冲响应（wav 字节）。
     * @return true = 卷积可用；false = 这轮没有真 IR（混响仍能工作，走算法内核）
     */
    fun loadIr(bytes: ByteArray): Boolean =
        handle != 0L && nativeLoadIr(handle, bytes) != 0

    /** 是否已装好 IR */
    val irReady: Boolean
        get() = handle != 0L && nativeIrReady(handle) != 0

    /**
     * 卷积诊断：[就绪, 启用, 分区数, 已处理块数, 最近湿声峰值]。
     * 开了混响却听不出效果时，先看这四个数：全 0 表示卷积根本没跑。
     */
    fun convDebug(): IntArray {
        val values = IntArray(10)


        if (handle != 0L) nativeConvDebug(handle, values)
        return values
    }

    /**
     * 头追空间音频（HRTF 双耳渲染）。
     *
     * @return true = 真的可用（Steam Audio 已链上并初始化成功）；
     *         false = 这轮不可用（没 SDK / 不是立体声），**不要假装打开了**。
     */
    fun setHrtf(enabled: Boolean): Boolean {
        if (handle == 0L) return false
        val ok = nativeSetHrtf(handle, enabled) != 0
        hrtfEnabled = enabled && ok
        return ok
    }

    /** 头部朝向：右(3) + 上(3) + 前(3)，与 Steam Audio 监听者坐标系一致 */
    fun setHrtfListener(values: FloatArray) {
        if (handle == 0L || values.size < 9) return
        if (!hrtfEnabled) return
        nativeSetHrtfListener(handle, values)
    }

    val hrtfReady: Boolean
        get() = handle != 0L && nativeHrtfReady(handle) != 0

    /** 诊断：[可用, 累计块数, 最近一块左右差, 被清零样本数] */
    fun hrtfDebug(): IntArray {
        val values = IntArray(4)
        if (handle != 0L) nativeHrtfDebug(handle, values)
        return values
    }





    /**
     * 处理耗时统计（真机上判断"会不会爆音"的硬指标）。
     *
     * blocks 块数 / last 最近一块 / avg 平均 / max 最大（纳秒）/
     * overBudget 超过预算次数 / budget 预算（纳秒，= 块播放时长的一半）。
     */
    data class Timing(
        val blocks: Long,
        val lastNs: Long,
        val avgNs: Long,
        val maxNs: Long,
        val overBudget: Int,
        val budgetNs: Long,
    )

    fun timing(): Timing? {
        if (handle == 0L) return null
        val values = FloatArray(6)
        nativeTiming(handle, values)
        return Timing(
            blocks = values[0].toLong(),
            lastNs = values[1].toLong(),
            avgNs = values[2].toLong(),
            maxNs = values[3].toLong(),
            overBudget = values[4].toInt(),
            budgetNs = values[5].toLong(),
        )
    }


    val isEqEnabled: Boolean
        get() = handle != 0L && nativeEqEnabled(handle)

    /** UI 线程调用；返回写入的 bin 数，0 表示这一帧没有新数据 */
    fun analyze(bins: FloatArray): Int {
        if (handle == 0L || bins.isEmpty()) return 0
        return nativeAnalyze(handle, bins, bins.size)
    }

    /**
     * 假无损：取一次统计。
     *
     * 内部会先补做最多 16 帧 FFT（约 1.5 秒音频），所以**只在 UI 线程调**。
     * 返回 null = 这条会话没有鉴别器（so 未加载 / 创建失败），界面要如实说"不可用"。
     */
    fun pollLossless(): LosslessReport? {
        if (handle == 0L) return null
        val out = DoubleArray(LosslessReport.SLOTS)
        return if (nativeLosslessPoll(handle, out) == LosslessReport.SLOTS) {
            LosslessReport.fromSlots(out)
        } else {
            null
        }
    }

    /** 清空鉴别统计（切歌时调） */
    fun resetLossless() {
        if (handle != 0L) nativeLosslessReset(handle)
    }

    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    private external fun nativeCreate(
        sampleRate: Int,
        channels: Int,
        fftSize: Int,
        binCount: Int,
    ): Long

    private external fun nativeDestroy(handle: Long)

    private external fun nativeProcessBlock(
        handle: Long,
        input: ByteBuffer,
        inputOffset: Int,
        lengthBytes: Int,
        output: ByteBuffer?,
        outputOffset: Int,
        gain: Float,
        applyGain: Boolean,
        statsOut: FloatArray,
    ): Boolean

    private external fun nativeAnalyze(handle: Long, binsOut: FloatArray, maxBins: Int): Int
    private external fun nativeLosslessPoll(handle: Long, out: DoubleArray): Int
    private external fun nativeLosslessReset(handle: Long)

    private external fun nativeSetEq(
        handle: Long,
        enabled: Boolean,
        bands: Int,
        gainsDb: FloatArray,
    )

    private external fun nativeEqEnabled(handle: Long): Boolean

    private external fun nativeSetVinyl(
        handle: Long,
        enabled: Boolean,
        amount: Float,
        tube: Boolean,
        noise: Boolean,
        wow: Boolean,
    )

    private external fun nativeVinylEnabled(handle: Long): Boolean

    private external fun nativeTiming(handle: Long, out: FloatArray)

    private external fun nativeSetSurround(handle: Long, mode: Int, amount: Float, speedHz: Float)

    private external fun nativeSurroundMode(handle: Long): Int

    private external fun nativeSetReverb(handle: Long, preset: Int, wet: Float)

    private external fun nativeReverbPreset(handle: Long): Int

    private external fun nativeSetReverbMix(handle: Long, dry: Float, wetGain: Float)

    private external fun nativeLoadIr(handle: Long, bytes: ByteArray): Int

    private external fun nativeIrReady(handle: Long): Int

    private external fun nativeConvDebug(handle: Long, out: IntArray)

    private external fun nativeSetHrtf(handle: Long, on: Boolean): Int

    private external fun nativeSetHrtfListener(handle: Long, values: FloatArray)

    private external fun nativeHrtfReady(handle: Long): Int

    private external fun nativeHrtfDebug(handle: Long, out: IntArray)





}
