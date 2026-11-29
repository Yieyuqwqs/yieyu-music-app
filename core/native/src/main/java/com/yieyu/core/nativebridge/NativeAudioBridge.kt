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

    private external fun nativeVersion(): String
}
