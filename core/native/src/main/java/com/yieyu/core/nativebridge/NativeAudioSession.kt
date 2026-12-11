package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 会话式音频处理（C 侧实现，见 cpp/audio_session.cpp）。
 *
 * 为什么这么切：音频回调里做的事越少越安全。这条经验来自同作者的另一个项目
 * （Yieyu-music-lxsp 的 VisualizerTap）——它音频线程只往环形缓冲拷样本，
 * FFT 交给调用方线程做。
 *
 * 于是职责分成两半：
 * - 音频线程：[feedBlock] 一次 JNI：可选增益 + 环形缓冲入队 + 统计（零分配）；
 * - UI/播放器线程：[analyze] 一次 JNI：取最近一帧做 FFT + 分带。
 *
 * 缓冲区契约：direct + 小端 PCM16；offset 是相对 buffer 基地址的绝对偏移
 * （native 直接加到 GetDirectBufferAddress 上），且
 * `[offset, offset+lengthBytes)` 必须落在 [position, limit] 窗口内、
 * offset 帧对齐、lengthBytes 是整帧字节数。非法直接返回失败不进 JNI，
 * 调用方回退字节直传。
 *
 * 线程/生命周期：句柄由 [NativeHandleGuard] 守卫，close 与 feed/setter/analyze
 * 真互斥（换歌销毁不会与在途 JNI 撞出 use-after-free）；忘 close 有兜底回收。
 * setter 全部返回是否真的下发，参数统一做有限性/范围校验（NaN 回退默认）。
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

    private val guard = NativeHandleGuard { handle -> nativeDestroy(handle) }

    /** HRTF 是否真的开着（不可用时保持 false，避免对着空气发朝向消息） */
    private val hrtfEnabled = AtomicBoolean(false)

    /** 复用统计缓冲：音频线程零分配（旧实现每块 new BlockStats 又被丢弃） */
    private val statsBuffer = FloatArray(4)

    val isReady: Boolean get() = guard.isReady

    /** 致命 JNI 错误（缺符号等），null = 正常 */
    val fatalError: String? get() = guard.fatalError

    init {
        if (NativeAudioBridge.isUsable &&
            NativeValidate.validRateChannels(sampleRate, channels) &&
            validFftSize(fftSize) && binCount in 1..256
        ) {
            try {
                guard.install(nativeCreate(sampleRate, channels, fftSize, binCount))
            } catch (e: LinkageError) {
                guard.markFatal(e)
            }
        }
        guard.registerForCleanup(this)
    }

    /**
     * 音频线程调用，零分配版本（播放链路用这个）。
     *
     * [applyGain] = false 时 C 侧只做 memcpy，输出与输入逐字节一致。
     * 返回 false 表示"这条路不可用"（so 没加载 / 缓冲区非法 / 会话没建起来），
     * 调用方必须回退，绝不能当作"处理成功但没数据"。
     * gain 非有限时按 1.0 处理（不静音、不 UB）。
     */
    fun feedBlock(
        input: ByteBuffer,
        inputOffset: Int,
        lengthBytes: Int,
        output: ByteBuffer?,
        outputOffset: Int,
        gain: Float,
        applyGain: Boolean,
    ): Boolean {
        val frameBytes = channels * 2
        if (lengthBytes <= 0 || frameBytes <= 0 || lengthBytes % frameBytes != 0) return false
        if (!NativeValidate.isUsableBuffer(input, writable = false)) return false
        if (inputOffset % frameBytes != 0) return false
        if (!NativeValidate.rangeWithinWindow(input, inputOffset, lengthBytes)) return false
        if (output != null) {
            if (!NativeValidate.isUsableBuffer(output, writable = true)) return false
            if (outputOffset % frameBytes != 0) return false
            if (!NativeValidate.rangeWithinWindow(output, outputOffset, lengthBytes)) {
                return false
            }
        }
        val safeGain = NativeValidate.finiteOr(gain, 1f)
        return guard.withHandle { handle ->
            nativeProcessBlock(
                handle,
                input,
                inputOffset,
                lengthBytes,
                output,
                outputOffset,
                safeGain,
                applyGain,
                statsBuffer,
            )
        } ?: false
    }

    /**
     * 带统计的版本（诊断用，会分配 [BlockStats]，别放音频热路径）。
     * 返回 null 表示这条路不可用，调用方必须回退。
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
        val ok = feedBlock(input, inputOffset, lengthBytes, output, outputOffset, gain, applyGain)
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
     * 增益是 dB：空数组 = 全 0dB 清零，不足 31 补 0，超过截断，非有限回退 0dB。
     * bands 只接受 0/10/31，其它值拒绝并保留旧设置。
     */
    fun setEq(enabled: Boolean, bands: Int = 31, gainsDb: FloatArray = FloatArray(31)): Boolean {
        if (bands != 0 && bands != 10 && bands != 31) return false
        val sanitized = NativeValidate.sanitizeGains31(gainsDb)
        return guard.withHandle { nativeSetEq(it, enabled, bands, sanitized) } != null
    }

    val isEqEnabled: Boolean
        get() = guard.withHandle { nativeEqEnabled(it) } ?: false

    /**
     * 味精（模拟黑胶 / 胆机）。enabled = false 时完全旁路。
     * amount 0..1，NaN/±Inf 回退默认强度。
     */
    fun setVinyl(
        enabled: Boolean,
        amount: Float,
        tube: Boolean,
        noise: Boolean,
        wow: Boolean,
    ): Boolean {
        val sanitized = NativeValidate.clampFinite(
            amount, 0f, 1f, NativeValidate.DEFAULT_VINYL_AMOUNT,
        )
        return guard.withHandle {
            nativeSetVinyl(it, enabled, sanitized, tube, noise, wow)
        } != null
    }

    val isVinylEnabled: Boolean
        get() = guard.withHandle { nativeVinylEnabled(it) } ?: false

    /**
     * 环绕声。
     * @param mode 0=关 1=声场 2=沉浸 3=旋转（越界钳制）
     * @param amount 强度 0..1（NaN 回退默认）
     * @param speedHz 旋转速度 0.02..0.60（NaN 回退默认，其它模式忽略）
     */
    fun setSurround(mode: Int, amount: Float, speedHz: Float): Boolean {
        val safeAmount = NativeValidate.clampFinite(
            amount, 0f, 1f, NativeValidate.DEFAULT_SURROUND_AMOUNT,
        )
        val safeSpeed = NativeValidate.clampFinite(
            speedHz, 0.02f, 0.6f, NativeValidate.DEFAULT_SURROUND_SPEED_HZ,
        )
        return guard.withHandle {
            nativeSetSurround(it, mode.coerceIn(0, 3), safeAmount, safeSpeed)
        } != null
    }

    /** 当前环绕模式（0 = 关），给诊断用 */
    val surroundMode: Int
        get() = guard.withHandle { nativeSurroundMode(it) } ?: 0

    /**
     * 混响：preset 0=关 1=电话 2=教室 3=大厅 4=电影院 5=卫生间（上限 13，越界钳制）。
     * wet 0..1，NaN 回退默认。装了 IR 时走真实卷积，没装就回退算法混响。
     */
    fun setReverb(preset: Int, wet: Float): Boolean {
        val safeWet = NativeValidate.clampFinite(
            wet, 0f, 1f, NativeValidate.DEFAULT_REVERB_WET,
        )
        return guard.withHandle {
            nativeSetReverb(it, preset.coerceIn(0, NativeValidate.MAX_REVERB_PRESET), safeWet)
        } != null
    }

    /**
     * 干/湿双音量：对应老项目的「原声音量 / 效果音量」。
     * dry 0..2（NaN 回退 1.0），wetGain 0..3（NaN 回退 0.84），
     * 与 SpectrumAudioProcessor 的钳制范围统一。
     */
    fun setReverbMix(dry: Float, wetGain: Float): Boolean {
        val safeDry = NativeValidate.clampFinite(
            dry, 0f, 2f, NativeValidate.DEFAULT_REVERB_DRY,
        )
        val safeWetGain = NativeValidate.clampFinite(
            wetGain, 0f, NativeValidate.MAX_REVERB_WET_GAIN,
            NativeValidate.DEFAULT_REVERB_WET_GAIN,
        )
        return guard.withHandle { nativeSetReverbMix(it, safeDry, safeWetGain) } != null
    }

    /** 当前混响预设（0 = 关） */
    val reverbPreset: Int
        get() = guard.withHandle { nativeReverbPreset(it) } ?: 0

    /**
     * 装载脉冲响应（wav 字节）。
     * @return true = 卷积可用；false = 这轮没有真 IR（混响仍能工作，走算法内核）
     */
    fun loadIr(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        return guard.withHandle { nativeLoadIr(it, bytes) != 0 } ?: false
    }

    /** 是否已装好 IR */
    val irReady: Boolean
        get() = guard.withHandle { nativeIrReady(it) != 0 } ?: false

    /**
     * 卷积诊断：[就绪, 启用, 分区数, 已处理块数, 最近湿声峰值]。
     * 开了混响却听不出效果时，先看这四个数：全 0 表示卷积根本没跑。
     * 诊断路径会分配数组，不要放音频线程。
     */
    fun convDebug(): IntArray {
        val values = IntArray(10)
        guard.withHandle { nativeConvDebug(it, values) }
        return values
    }

    /**
     * 头追空间音频（HRTF 双耳渲染）。
     *
     * @return true = 真的可用（Steam Audio 已链上并初始化成功）；
     *         false = 这轮不可用（没 SDK / 不是立体声），**不要假装打开了**。
     *         关闭时返回 false 表示"已关"（与旧语义一致）。
     */
    fun setHrtf(enabled: Boolean): Boolean {
        val ok = guard.withHandle { nativeSetHrtf(it, enabled) != 0 } ?: false
        hrtfEnabled.set(enabled && ok)
        return ok
    }

    /**
     * 头部朝向：右(3) + 上(3) + 前(3)，与 Steam Audio 监听者坐标系一致。
     * 少于 9 个值或含非有限值直接拒绝（不补零发零向量）。
     * @return true = 已下发
     */
    fun setHrtfListener(values: FloatArray): Boolean {
        if (!NativeValidate.isValidListener(values)) return false
        if (!hrtfEnabled.get()) return false
        return guard.withHandle { nativeSetHrtfListener(it, values) } != null
    }

    val hrtfReady: Boolean
        get() = guard.withHandle { nativeHrtfReady(it) != 0 } ?: false

    /** 诊断：[可用, 累计块数, 最近一块左右差, 被清零样本数] */
    fun hrtfDebug(): IntArray {
        val values = IntArray(4)
        guard.withHandle { nativeHrtfDebug(it, values) }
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

    /**
     * 零分配版耗时统计：写进调用方复用的 [out]（至少 6 个槽位：
     * blocks/lastUs/avgUs/maxUs/overBudget/budgetUs 的 float 形式（时间槽位为微秒，native 协议））。
     * @return true = 已写入
     */
    fun timingInto(out: FloatArray): Boolean {
        if (out.size < 6) return false
        return guard.withHandle { nativeTiming(it, out) } != null
    }

    /** 诊断版（会分配，音频线程请用 [timingInto]） */
    fun timing(): Timing? {
        val values = FloatArray(6)
        if (!timingInto(values)) return null
        return Timing(
            blocks = values[0].toLong(),
            lastNs = (values[1] * 1000f).toLong(), // native 微秒 → 纳秒
            avgNs = (values[2] * 1000f).toLong(), // native 微秒 → 纳秒
            maxNs = (values[3] * 1000f).toLong(), // native 微秒 → 纳秒
            overBudget = values[4].toInt(),
            budgetNs = (values[5] * 1000f).toLong(), // native 微秒 → 纳秒
        )
    }

    /**
     * 人声：mode 0=原唱 1=伴奏 2=人声增强，strength 0..1。
     * 插在主增益后、味精/EQ 前。本会话从未启用时 mode=0 完全旁路
     * （零延迟）；启用过后常驻内核延迟线（约 46ms），模式切换无跳变，
     * flush 重建会话后回到零延迟。取舍全文见 audio_engine.h。
     * @return true = 已下发；false = 参数非法/内核建不起来（旧设置保留）
     */
    fun setVocal(mode: Int, strength: Float): Boolean {
        if (mode !in NativeVocal.MODE_ORIGINAL..NativeVocal.MODE_ENHANCE) return false
        if (!strength.isFinite()) return false
        return guard.withHandle {
            nativeSetVocal(it, mode, strength.coerceIn(0f, 1f)) != 0
        } ?: false
    }

    /**
     * 耳机校正 EQ：型号 id 见 [NativeHeadphoneEq.PROFILES]，强度 0..1
     * 缩放全部增益。插在效果链最末。从未启用时关闭不建内核；
     * 启用过后常驻，关闭淡出后逐字节直通。
     * @return true = 已下发；false = 参数非法/内核建不起来（旧设置保留）
     */
    fun setHeadphoneEq(enabled: Boolean, profile: Int, strength: Float): Boolean {
        if (profile !in NativeHeadphoneEq.PROFILES.indices) return false
        if (!strength.isFinite()) return false
        return guard.withHandle {
            nativeSetHeadphoneEq(it, enabled, profile, strength.coerceIn(0f, 1f)) != 0
        } ?: false
    }

    /**
     * Crossfeed 串音：强度 0..1，0 = 关。插在环绕/HRTF 之后、
     * 耳机校正之前；中置/单声道内容恒等。
     * @return true = 已下发；false = 参数非法/内核建不起来
     */
    /**
     * 修复（去削波 + 降噪）：两项各开关+强度 0..1。插在主增益后、
     * 人声前；从未启用时两项都关不建内核（零延迟），启用过后常驻
     * 约 46ms 延迟线，关掉逐字节直通。取舍全文见 audio_engine.h。
     * @return true = 已下发；false = 参数非法/内核建不起来
     */
    fun setRestore(
        declipEnabled: Boolean,
        declipStrength: Float,
        denoiseEnabled: Boolean,
        denoiseStrength: Float,
    ): Boolean {
        if (!declipStrength.isFinite() || !denoiseStrength.isFinite()) return false
        return guard.withHandle {
            nativeSetRestore(
                it,
                declipEnabled,
                declipStrength.coerceIn(0f, 1f),
                denoiseEnabled,
                denoiseStrength.coerceIn(0f, 1f),
            ) != 0
        } ?: false
    }

    fun setCrossfeed(strength: Float): Boolean {
        if (!strength.isFinite()) return false
        return guard.withHandle {
            nativeSetCrossfeed(it, strength.coerceIn(0f, 1f)) != 0
        } ?: false
    }

    /**
     * 8D 旋转：开关 + 速度 Hz（0.02..0.5）+ 强度 0..1。插在环绕/HRTF
     * 之后、Crossfeed 之前；从未启用时关不建内核，启用过常驻，
     * 关掉强度平滑归零逐字节直通。单声道素材直通。
     */
    fun setOrbit8d(enabled: Boolean, speedHz: Float, strength: Float): Boolean {
        if (!speedHz.isFinite() || !strength.isFinite()) return false
        return guard.withHandle {
            nativeSetOrbit8d(
                it,
                enabled,
                speedHz.coerceIn(NativeOrbit8d.MIN_SPEED_HZ, NativeOrbit8d.MAX_SPEED_HZ),
                strength.coerceIn(0f, 1f),
            ) != 0
        } ?: false
    }

    /**
     * 相位/电平分析快照（UI 线程节流约 15fps 调）：相关系数/声像/
     * 中侧比/李萨如点，数据来自会话立体声抽头（效果后输出）。
     * 无新数据返回 null，调用方保留上一帧，不清零闪烁。
     */
    fun analyzeStereo(): AnalyzerSnapshot? {
        val stats = FloatArray(AnalyzerSnapshot.STATS_COUNT)
        val gonio = FloatArray(AnalyzerSnapshot.MAX_POINTS * 2)
        val points = guard.withHandle { nativeAnalyzeStereo(it, stats, gonio) } ?: 0
        return AnalyzerSnapshot.fromNative(stats, gonio, points)
    }

    /**
     * R128 响度快照（非音频线程，2-4Hz 轮询）。测的是增益前原始输入。
     * @return null = 会话/内核不可用，调用方冻结增益、显示未知，
     *         绝不能把 null 当静音；可用但没数据时各响度为 -inf。
     */
    fun loudnessSnapshot(): NativeLoudness.Snapshot? {
        val doubles = DoubleArray(6)
        val longs = LongArray(2)
        val ok = guard.withHandle { nativeLoudnessSnapshot(it, doubles, longs) }
            ?: return null
        if (!ok) return null
        return NativeLoudness.Snapshot(
            momentaryLufs = doubles[0],
            shortTermLufs = doubles[1],
            integratedLufs = doubles[2],
            truePeakDbtp = doubles[3],
            samplePeakDbfs = doubles[4],
            durationSeconds = doubles[5],
            frames = longs[0],
            gatedBlocks = longs[1],
        )
    }

    /** 假无损判决（非音频线程）；不可用返回 [NativeLossless.Report.UNKNOWN] */
    fun losslessReport(): NativeLossless.Report {
        val values = FloatArray(5)
        val ok = guard.withHandle { nativeLosslessReport(it, values) }
            ?: return NativeLossless.Report.UNKNOWN
        if (!ok) return NativeLossless.Report.UNKNOWN
        return NativeLossless.Report(
            cutoffHz = values[0],
            dropDb = values[1],
            confidence = values[2].toInt().coerceIn(0, 100),
            verdict = NativeLossless.Verdict.fromCode(values[3].toInt()),
            analyzedSeconds = values[4],
        )
    }

    /**
     * 四段压缩 + 激励器：挂在 EQ 后、混响前。enabled=false 时会话完全
     * 不调用内核（逐字节直通）；首次启用才建内核，建不起来如实返回 false。
     * 参数先 normalized（非有限回退平坦），段序 低/中低/中高/高。
     */
    fun setMultiband(enabled: Boolean, params: NativeMultiband.Params): Boolean {
        val safe = params.normalized()
        return guard.withHandle {
            nativeSetMultiband(
                it,
                enabled,
                safe.gainDb.toFloatArray(),
                safe.thresholdDb.toFloatArray(),
                safe.ratio.toFloatArray(),
                safe.exciter,
            ) != 0
        } ?: false
    }

    /**
     * 动态范围扩展器：挂在 EQ 后、多段压缩前。enabled=false 时会话
     * 完全不调用内核（逐字节直通）；首次启用才建内核，建不起来
     * 如实返回 false。参数先 normalized（非有限回退默认）。
     */
    fun setExpander(enabled: Boolean, params: NativeExpander.Params): Boolean {
        val safe = params.normalized()
        return guard.withHandle {
            nativeSetExpander(
                it,
                enabled,
                safe.mode,
                safe.thresholdDb,
                safe.ratio,
                safe.attackMs,
                safe.releaseMs,
            ) != 0
        } ?: false
    }

    /**
     * 房间声学修正 EQ：31 段校正曲线（第二个 EQ31 实例，链尾）。
     * 增益先统一钳到 -12..+6dB（防爆音限幅），非有限段回 0dB；
     * 从未启用且 enabled=false 时不建内核。
     */
    fun setRoomEq(enabled: Boolean, gainsDb: FloatArray): Boolean {
        val safe = FloatArray(31) { index ->
            NativeValidate.clampFinite(
                gainsDb.getOrNull(index) ?: 0f, -12f, 6f, 0f,
            )
        }
        return guard.withHandle {
            nativeSetRoomEq(it, enabled, safe) != 0
        } ?: false
    }

    /** 清空响度/假无损累积（切歌/seek）；不动效果状态 */
    fun resetAnalysis(): Boolean =
        guard.withHandle { nativeResetAnalysis(it) } != null

    /**
     * UI 线程调用；返回写入的 bin 数，0 表示这一帧没有新数据。
     * 部分写入时尾部清零，不让上一帧旧值冒充；native 回报越界整帧作废并清零。
     */
    fun analyze(bins: FloatArray): Int {
        if (bins.isEmpty()) return 0
        val written = guard.withHandle { nativeAnalyze(it, bins, bins.size) } ?: 0
        return NativeAudioBridge.sanitizeBinCount(written, bins)
    }

    override fun close() {
        hrtfEnabled.set(false)
        guard.close()
    }

    private external fun nativeCreate(
        sampleRate: Int,
        channels: Int,
        fftSize: Int,
        binCount: Int,
    ): Long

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

    private external fun nativeSetVocal(handle: Long, mode: Int, strength: Float): Int

    private external fun nativeSetMultiband(
        handle: Long,
        enabled: Boolean,
        gainDb: FloatArray,
        thresholdDb: FloatArray,
        ratio: FloatArray,
        exciter: Float,
    ): Int

    private external fun nativeSetExpander(
        handle: Long,
        enabled: Boolean,
        mode: Int,
        thresholdDb: Float,
        ratio: Float,
        attackMs: Float,
        releaseMs: Float,
    ): Int

    private external fun nativeSetRoomEq(
        handle: Long,
        enabled: Boolean,
        gainsDb: FloatArray,
    ): Int

    private external fun nativeSetHeadphoneEq(
        handle: Long,
        enabled: Boolean,
        profile: Int,
        strength: Float,
    ): Int

    private external fun nativeSetCrossfeed(handle: Long, strength: Float): Int
    private external fun nativeSetOrbit8d(
        handle: Long, enabled: Boolean, speedHz: Float, strength: Float,
    ): Int
    private external fun nativeAnalyzeStereo(
        handle: Long, statsOut: FloatArray, gonioOut: FloatArray,
    ): Int

    private external fun nativeSetRestore(
        handle: Long,
        declipEnabled: Boolean,
        declipStrength: Float,
        denoiseEnabled: Boolean,
        denoiseStrength: Float,
    ): Int

    private external fun nativeLoudnessSnapshot(
        handle: Long,
        doubles: DoubleArray,
        longs: LongArray,
    ): Boolean

    private external fun nativeLosslessReport(handle: Long, out: FloatArray): Boolean

    private external fun nativeResetAnalysis(handle: Long)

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

    companion object {
        /** FFT 点数必须是 256..16384 的 2 的幂（native 会 round，Kotlin 先挡脏值） */
        internal fun validFftSize(fftSize: Int): Boolean =
            fftSize in 256..16_384 && (fftSize and (fftSize - 1)) == 0

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
