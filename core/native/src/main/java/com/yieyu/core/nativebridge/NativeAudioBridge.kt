package com.yieyu.core.nativebridge

/**
 * JNI 桥：唯一持有 libyieyu_native 的地方。
 * 加载失败不会崩溃，所有方法都会优雅降级（返回空/原样）。
 */
object NativeAudioBridge {

    /** FFT 点数：1024 点时约 43ms 一帧（44.1kHz） */
    const val FFT_SIZE = 1024

    /** UI 柱子数 */
    const val BIN_COUNT = 32

    /** 31 段均衡的段数（三分之一倍频程 20Hz~20kHz） */
    const val EQ_PRESET_BANDS = 31

    private const val LIBRARY_NAME = "yieyu_native"

    val isAvailable: Boolean
    private val loadError: String?

    init {
        var available = false
        var error: String? = null
        try {
            System.loadLibrary(LIBRARY_NAME)
            available = true
        } catch (t: Throwable) {
            error = t.message ?: t.javaClass.simpleName
        }
        isAvailable = available
        loadError = error
    }

    fun loadError(): String? = loadError

    /** 就地乘增益（1.0f = 原样），限幅在 C 层做 */
    fun applyGain(pcm: ShortArray, length: Int, gain: Float) {
        if (!isAvailable || length <= 0 || gain == 1f) return
        nativeApplyGain(pcm, length, gain)
    }

    /**
     * 软限幅增益（播放链路用这个）：0.8 满量程内保持线性，超过后按 tanh 曲线压缩，
     * 增益 > 1 时不会把波形削成方波（硬限幅在 C 里叫 [applyGain]）。
     */
    fun applyGainSoft(pcm: ShortArray, length: Int, gain: Float) {
        if (!isAvailable || length <= 0 || gain == 1f) return
        nativeApplyGainSoft(pcm, length, gain)
    }

    /**
     * 算频谱，写进 [outBins]，返回实际写入的 bin 数。
     * 实时路径请复用 [outBins]，不要每帧 new。
     */
    fun spectrum(pcm: ShortArray, length: Int, channels: Int, outBins: FloatArray): Int {
        if (!isAvailable || length <= 0 || outBins.isEmpty()) return 0
        return nativeSpectrum(pcm, length, channels, FFT_SIZE, outBins)
    }

    fun peakLevel(pcm: ShortArray, length: Int, channels: Int): Float =
        if (!isAvailable || length <= 0) 0f else nativePeakLevel(pcm, length, channels)

    val version: String
        get() = if (isAvailable) nativeVersion() else "native-unavailable"

    /**
     * 是否在编译期真的链接了 Steam Audio。
     *
     * 这条必须能被查询：老项目的教训是 CMake 里"没有 .so 就编空壳"，
     * 而代码看上去一切正常，最后发布版里的头追其实是 stub。
     */
    val phononAvailable: Boolean
        get() = isAvailable && nativePhononAvailable()

    /** STEAMAUDIO_VERSION；stub 时 0 */
    val phononVersion: Int
        get() = if (isAvailable) nativePhononVersion() else 0

    /** 真建一次上下文：1 成功 / -1 失败 / 0 stub */
    fun phononSmoke(): Int = if (isAvailable) nativePhononSmoke() else 0

    // ---- native ----
    private external fun nativeSpectrum(
        pcm: ShortArray,
        length: Int,
        channels: Int,
        fftSize: Int,
        outBins: FloatArray,
    ): Int

    private external fun nativeApplyGain(pcm: ShortArray, length: Int, gain: Float)

    private external fun nativeApplyGainSoft(pcm: ShortArray, length: Int, gain: Float)

    private external fun nativePeakLevel(pcm: ShortArray, length: Int, channels: Int): Float

    /**
     * 内置均衡曲线组数；so 未加载返回 0（界面据此显示"不可用"，不伪造）。
     */
    val eqPresetCount: Int
        get() = if (isAvailable) nativeEqPresetCount() else 0

    /**
     * 取第 [preset] 组的 31 段增益（dB）。
     *
     * 曲线表的唯一真相在 C++（`dsp/eq31_presets.h`）：Kotlin 只拿数据画图，
     * 不再自己按频率插值算曲线，避免两边各算一套。
     *
     * @return 31 个 dB 值；so 未加载 / preset 非法时返回 null（**不要**当成全 0dB）
     */
    fun eqPresetGains(preset: Int): FloatArray? {
        if (!isAvailable || preset < 0) return null
        val out = FloatArray(EQ_PRESET_BANDS)
        return if (nativeEqPresetGains(preset, out) == EQ_PRESET_BANDS) out else null
    }

    private external fun nativeEqPresetCount(): Int
    private external fun nativeEqPresetGains(preset: Int, gainsDb: FloatArray): Int

    private external fun nativeVersion(): String

    private external fun nativePhononAvailable(): Boolean
    private external fun nativePhononVersion(): Int
    private external fun nativePhononSmoke(): Int
}
