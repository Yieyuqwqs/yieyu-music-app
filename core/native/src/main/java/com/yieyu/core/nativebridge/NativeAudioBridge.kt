package com.yieyu.core.nativebridge

/**
 * JNI 桥：唯一持有 libyieyu_native 的地方。
 * 加载失败不会崩溃，所有方法都会优雅降级（返回空/原样）。
 *
 * 参数契约（入口统一校验，非法直接失败、不进 JNI）：
 * - [length] 必须在 `1..pcm.size`（传超长会让 native 读越界）；
 * - [channels] 必须在 `1..8`，且 length 是声道数的整数倍（整帧）；
 * - gain 必须有限（NaN/±Inf 直接忽略，不把 UB 喂给 native）。
 *
 * 老 so 缺符号（UnsatisfiedLinkError）时记录并永久降级，
 * 不让每个调用方每帧重复抛、重复分配异常。
 */
object NativeAudioBridge {

    /** FFT 点数：1024 点时约 43ms 一帧（44.1kHz） */
    const val FFT_SIZE = 1024

    /** UI 柱子数 */
    const val BIN_COUNT = 32

    /** 31 段均衡的段数（三分之一倍频程 20Hz~20kHz） */
    const val EQ_PRESET_BANDS = 31

    /** so 不可用时 [version] 的占位值：自检页靠它与真实版本号区分 */
    const val UNAVAILABLE = "native-unavailable"

    private const val LIBRARY_NAME = "yieyu_native"

    /** so 是否加载成功（只代表库在，不代表每个符号都在） */
    val isAvailable: Boolean
    private val loadError: String?

    /** 缺符号等致命链接错误；非 null 后所有入口降级 */
    @Volatile
    private var symbolError: String? = null

    /** 真正可用的判据：so 加载成功且没撞上缺符号 */
    val isUsable: Boolean get() = isAvailable && symbolError == null

    init {
        var available = false
        var error: String? = null
        try {
            System.loadLibrary(LIBRARY_NAME)
            available = true
        } catch (t: Throwable) {
            // 类初始化期：连 OOM 都只能先记下，否则整个类加载失败更难降级
            error = t.message ?: t.javaClass.simpleName
        }
        isAvailable = available
        loadError = error
    }

    fun loadError(): String? = loadError ?: symbolError

    /** 就地乘增益（1.0f = 原样），限幅在 C 层做 */
    fun applyGain(pcm: ShortArray, length: Int, gain: Float) {
        if (!isUsable || !validLength(pcm, length) || !gain.isFinite() || gain == 1f) return
        guarded { nativeApplyGain(pcm, length, gain) }
    }

    /**
     * 软限幅增益（播放链路用这个）：0.8 满量程内保持线性，超过后按 tanh 曲线压缩，
     * 增益 > 1 时不会把波形削成方波（硬限幅在 C 里叫 [applyGain]）。
     */
    fun applyGainSoft(pcm: ShortArray, length: Int, gain: Float) {
        if (!isUsable || !validLength(pcm, length) || !gain.isFinite() || gain == 1f) return
        guarded { nativeApplyGainSoft(pcm, length, gain) }
    }

    /**
     * 算频谱，写进 [outBins]，返回实际写入的 bin 数。
     * 实时路径请复用 [outBins]，不要每帧 new。
     * 只写了部分 bin 时尾部清零，不让上一帧的旧值冒充这一帧。
     */
    fun spectrum(pcm: ShortArray, length: Int, channels: Int, outBins: FloatArray): Int {
        if (!isUsable || !validLength(pcm, length) || !validChannels(length, channels) ||
            outBins.isEmpty()
        ) {
            return 0
        }
        val written = guarded(0) { nativeSpectrum(pcm, length, channels, FFT_SIZE, outBins) }
        return sanitizeBinCount(written, outBins)
    }

    fun peakLevel(pcm: ShortArray, length: Int, channels: Int): Float {
        if (!isUsable || !validLength(pcm, length) || !validChannels(length, channels)) return 0f
        val peak = guarded(0f) { nativePeakLevel(pcm, length, channels) }
        return if (peak.isFinite() && peak > 0f) peak else 0f
    }

    val version: String
        get() = if (isUsable) guarded(UNAVAILABLE) { nativeVersion() }
        else UNAVAILABLE

    /**
     * 是否在编译期真的链接了 Steam Audio。
     *
     * 这条必须能被查询：老项目的教训是 CMake 里"没有 .so 就编空壳"，
     * 而代码看上去一切正常，最后发布版里的头追其实是 stub。
     */
    val phononAvailable: Boolean
        get() = isUsable && guarded(false) { nativePhononAvailable() }

    /** STEAMAUDIO_VERSION；stub 时 0 */
    val phononVersion: Int
        get() = if (isUsable) guarded(0) { nativePhononVersion() } else 0

    /** 真建一次上下文：1 成功 / -1 失败 / 0 stub */
    fun phononSmoke(): Int = if (isUsable) guarded(0) { nativePhononSmoke() } else 0

    /** 内置均衡曲线组数；so 未加载返回 0（界面据此显示"不可用"，不伪造） */
    val eqPresetCount: Int
        get() = if (isUsable) guarded(0) { nativeEqPresetCount() }.coerceAtLeast(0) else 0

    /**
     * 取第 [preset] 组的 31 段增益（dB）。
     *
     * 曲线表的唯一真相在 C++（`dsp/eq31_presets.h`）：Kotlin 只拿数据画图，
     * 不再自己按频率插值算曲线，避免两边各算一套。
     *
     * @return 31 个 dB 值；so 未加载 / preset 非法时返回 null（**不要**当成全 0dB）
     */
    fun eqPresetGains(preset: Int): FloatArray? {
        if (!isUsable || preset < 0) return null
        val out = FloatArray(EQ_PRESET_BANDS)
        val written = guarded(0) { nativeEqPresetGains(preset, out) }
        if (written != EQ_PRESET_BANDS) return null
        for (i in out.indices) if (!out[i].isFinite()) out[i] = 0f
        return out
    }

    private fun validLength(pcm: ShortArray, length: Int): Boolean =
        length in 1..pcm.size

    private fun validChannels(length: Int, channels: Int): Boolean =
        channels in 1..NativeValidate.MAX_CHANNELS && length % channels == 0

    /** bin 数钳到数组范围并清零尾部；native 回报越界值时整帧作废 */
    internal fun sanitizeBinCount(written: Int, bins: FloatArray): Int {
        if (written <= 0) return 0
        if (written > bins.size) {
            bins.fill(0f)
            return 0
        }
        for (i in written until bins.size) bins[i] = 0f
        for (i in 0 until written) if (!bins[i].isFinite()) bins[i] = 0f
        return written
    }

    /** 缺符号只记一次并降级；OOM 等 Error 不吞 */
    private inline fun <T> guarded(fallback: T, block: () -> T): T =
        try {
            block()
        } catch (e: LinkageError) {
            symbolError = e.message ?: e.javaClass.simpleName
            fallback
        }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: LinkageError) {
            symbolError = e.message ?: e.javaClass.simpleName
        }
    }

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

    /** 内置耳机校正型号数；so 未加载返回 0（目录校验据此判不可用） */
    val headphoneProfileCount: Int
        get() = if (isUsable) {
            guarded(0) { nativeHeadphoneProfileCount() }.coerceAtLeast(0)
        } else {
            0
        }

    private external fun nativeEqPresetCount(): Int
    private external fun nativeHeadphoneProfileCount(): Int
    private external fun nativeEqPresetGains(preset: Int, gainsDb: FloatArray): Int

    private external fun nativeVersion(): String

    private external fun nativePhononAvailable(): Boolean
    private external fun nativePhononVersion(): Int
    private external fun nativePhononSmoke(): Int
}
