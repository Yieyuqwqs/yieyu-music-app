package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 音频抽头的抽象。
 *
 * 为什么要抽接口：处理器的行为必须能在**纯 JVM 单测**里验证
 * （"不碰样本时逐字节一致"这条硬保证），而真正的实现要 JNI + .so。
 * 有了接口，测试可以注入一个假实现，把 Android/JNI 全部挡在外面。
 *
 * setter 统一返回 Boolean：true = 真的下发了，false = 这个抽头不支持/
 * 没就绪/参数被拒。默认实现返回 false，**不再静默丢设置**
 * （调用方据此判断）。
 */
interface SoundTap : Closeable {

    val isReady: Boolean

    /**
     * 音频线程调用：一次处理一块 PCM16。
     *
     * @return true 表示已在 [output] 写好等长样本；false 表示这条路不可用，
     *         调用方必须自己回退（绝不能被当作"处理成功但没数据"）
     */
    fun feed(
        input: ByteBuffer,
        inputOffset: Int,
        lengthBytes: Int,
        output: ByteBuffer,
        outputOffset: Int,
        gain: Float,
        applyGain: Boolean,
    ): Boolean

    /** UI 线程调用：取最新一帧频谱，返回写入的柱数；0 表示这帧没有新数据 */
    fun analyze(bins: FloatArray): Int

    /**
     * 人声：mode 0=原唱 1=伴奏 2=人声增强，strength 0..1。
     * 从未启用时 mode=0 零延迟旁路；启用过后常驻约 46ms 延迟线保状态，
     * 模式切换无跳变（取舍见 audio_engine.h）。
     */
    fun setVocal(mode: Int, strength: Float): Boolean = false

    /**
     * 四段压缩 + 激励器（EQ 后、混响前）。enabled=false 完全旁路；
     * 参数语义见 [NativeMultiband.Params]。
     */
    fun setMultiband(enabled: Boolean, params: NativeMultiband.Params): Boolean = false

    /**
     * 动态范围扩展器（EQ 后、多段压缩前）。enabled=false 完全旁路；
     * 参数语义见 [NativeExpander.Params]。
     */
    fun setExpander(enabled: Boolean, params: NativeExpander.Params): Boolean = false

    /**
     * 房间声学修正 EQ：31 段校正曲线（链尾独立 EQ31 实例）。
     * enabled=false 淡出后逐字节直通；增益钳在 -12..+6dB。
     */
    fun setRoomEq(enabled: Boolean, gainsDb: FloatArray): Boolean = false

    /**
     * 耳机校正 EQ：型号 id 见 [NativeHeadphoneEq.PROFILES]，强度 0..1。
     * 链尾处理；关闭/强度 0 且过渡完成时逐字节直通。
     */
    fun setHeadphoneEq(enabled: Boolean, profile: Int, strength: Float): Boolean = false

    /** Crossfeed 串音：强度 0..1，0 = 关；中置/单声道内容恒等 */
    fun setCrossfeed(strength: Float): Boolean = false

    /**
     * 8D 旋转：开关 + 速度 Hz（0.02..0.5）+ 强度 0..1。
     * 声源绕头双耳渲染（ILD+ITD+头影低通）；关掉逐字节直通。
     */
    fun setOrbit8d(enabled: Boolean, speedHz: Float, strength: Float): Boolean = false

    /** 相位/电平分析快照（UI 线程节流调）；无新数据/不支持返回 null */
    fun analyzeStereo(): AnalyzerSnapshot? = null

    /**
     * 修复（去削波 + 降噪）：两项各开关+强度 0..1，链首处理。
     * 从未启用时两项都关零延迟旁路；启用过后常驻约 46ms 延迟线
     * 保状态，关掉逐字节直通（取舍见 audio_engine.h）。
     */
    fun setRestore(
        declipEnabled: Boolean,
        declipStrength: Float,
        denoiseEnabled: Boolean,
        denoiseStrength: Float,
    ): Boolean = false

    /**
     * R128 响度快照（增益前原始输入，非音频线程 2-4Hz 轮询）。
     * null = 不可用，调用方冻结增益/显示未知，不许当静音。
     */
    fun loudnessSnapshot(): NativeLoudness.Snapshot? = null

    /** 假无损判决（增益/效果前原始输入）；不支持返回 UNKNOWN */
    fun losslessReport(): NativeLossless.Report = NativeLossless.Report.UNKNOWN

    /** 清空响度/假无损累积（切歌/seek） */
    fun resetAnalysis(): Boolean = false

    /**
     * 清空内部状态（ring/效果尾巴），seek/切歌时调，
     * 防止上一段的残响与频谱串到下一段。
     * @return true = 已清空；false = 不支持/不可用
     */
    fun flush(): Boolean = false

    /**
     * 设置 31 段 EQ（P2-①）。enabled = false 时必须回到逐字节透传。
     * 空 gainsDb = 全 0dB 清零。
     */
    fun setEq(enabled: Boolean, bands: Int, gainsDb: FloatArray): Boolean = false

    /** 挂上/摘掉"味精"（黑胶、胆机）。enabled=false 时必须完全旁路 */
    fun setVinyl(
        enabled: Boolean,
        amount: Float,
        tube: Boolean,
        noise: Boolean,
        wow: Boolean,
    ): Boolean = false

    /** 环绕：mode 0=关 1=声场 2=沉浸 3=旋转 */
    fun setSurround(mode: Int, amount: Float, speedHz: Float): Boolean = false

    /** 混响：preset 0=关 1=电话 2=教室 3=大厅 4=电影院 5=卫生间（上限 13） */
    fun setReverb(preset: Int, wet: Float): Boolean = false

    /** 干/湿双音量（原声 / 效果） */
    fun setReverbMix(dry: Float, wetGain: Float): Boolean = false

    /** 装载脉冲响应；返回 false 表示这轮没有真 IR（混响会回退算法内核） */
    fun loadIr(wav: ByteArray): Boolean = false

    /**
     * 头追空间音频（HRTF 双耳渲染）。
     * @return true = 真的可用；false = 这轮不可用（没链上 Steam Audio SDK），
     *         调用方必须如实显示"不可用"，不要假装打开。
     */
    fun setHrtf(enabled: Boolean): Boolean = false

    /** 头部朝向：右(3)+上(3)+前(3)，少于 9 个值拒绝；不可用时返回 false */
    fun setHrtfListener(values: FloatArray): Boolean = false

}

/**
 * 真正的实现：C 侧会话（audio_session.cpp）。
 *
 * 关键点：音频线程上只做 memcpy + 环形缓冲入队（见 yieyu_process_block），
 * **FFT 不在音频线程上跑** —— 这一点是照抄老项目 VisualizerTap 的做法。
 *
 * 并发：会话引用原子交换，所有入口先取本地副本；close/flush 与在途 feed
 * 的互斥由会话内部的句柄守卫保证（destroy 等在途 JNI 退出）。
 *
 * flush：native 暂无 session reset/flush 符号，这里用"重建会话 + 重放
 * 缓存设置"实现真清空（ring/EQ/混响尾巴全清）。自创建后
 * 没喂过数据时 flush 是空操作，避免 Media3 configure 后紧跟的 flush
 * 白白重建一次。若 native 后续提供 flush 符号，可在此切换实现。
 */
class NativeSoundTap(
    private val sampleRate: Int,
    private val channels: Int,
) : SoundTap {

    private val sessionRef = AtomicReference<NativeAudioSession?>(
        NativeAudioSession(
            sampleRate = sampleRate,
            channels = channels,
            fftSize = NativeAudioBridge.FFT_SIZE,
            binCount = NativeAudioBridge.BIN_COUNT,
        ),
    )

    private val closed = AtomicBoolean(false)

    /** 自创建/上次 flush 后成功喂入的块数；0 时 flush 无需重建 */
    private val fedBlocks = AtomicLong(0L)

    // ---- 缓存的设置（flush 重建后重放）；settingsLock 串行化 setter 与 flush ----
    private val settingsLock = Any()
    private var eqEnabled = false
    private var eqBands = 31
    private var eqGains: FloatArray = FloatArray(31)
    private var vinylEnabled = false
    private var vinylAmount = NativeValidate.DEFAULT_VINYL_AMOUNT
    private var vinylTube = true
    private var vinylNoise = true
    private var vinylWow = true
    private var surroundMode = 0
    private var surroundAmount = NativeValidate.DEFAULT_SURROUND_AMOUNT
    private var surroundSpeed = NativeValidate.DEFAULT_SURROUND_SPEED_HZ
    private var reverbPreset = 0
    private var reverbWet = NativeValidate.DEFAULT_REVERB_WET
    private var reverbDry = NativeValidate.DEFAULT_REVERB_DRY
    private var reverbWetGain = NativeValidate.DEFAULT_REVERB_WET_GAIN
    private var irWav: ByteArray? = null
    private var vocalMode = NativeVocal.MODE_ORIGINAL
    private var vocalStrength = DEFAULT_VOCAL_STRENGTH
    private var multibandEnabled = false
    private var multibandParams = NativeMultiband.Params()
    private var expanderEnabled = false
    private var expanderParams = NativeExpander.Params()
    private var roomEqEnabled = false
    private var roomEqGains: FloatArray = FloatArray(31)
    private var headphoneEnabled = false
    private var headphoneProfile = 0
    private var headphoneStrength = 1f
    private var crossfeedStrength = 0f
    private var orbit8dEnabled = false
    private var orbit8dSpeed = NativeOrbit8d.DEFAULT_SPEED_HZ
    private var orbit8dStrength = NativeOrbit8d.DEFAULT_STRENGTH
    private var declipEnabled = false
    private var declipStrength = NativeRestore.DEFAULT_DECLIP_STRENGTH
    private var denoiseEnabled = false
    private var denoiseStrength = NativeRestore.DEFAULT_DENOISE_STRENGTH
    private var hrtfRequested = false
    private var hrtfListener: FloatArray? = null

    override val isReady: Boolean get() = sessionRef.get()?.isReady == true

    override fun feed(
        input: ByteBuffer,
        inputOffset: Int,
        lengthBytes: Int,
        output: ByteBuffer,
        outputOffset: Int,
        gain: Float,
        applyGain: Boolean,
    ): Boolean {
        val session = sessionRef.get() ?: return false
        val ok = session.feedBlock(
            input = input,
            inputOffset = inputOffset,
            lengthBytes = lengthBytes,
            output = output,
            outputOffset = outputOffset,
            gain = gain,
            applyGain = applyGain,
        )
        if (ok) fedBlocks.incrementAndGet()
        return ok
    }

    override fun analyze(bins: FloatArray): Int =
        sessionRef.get()?.analyze(bins) ?: 0

    override fun setVocal(mode: Int, strength: Float): Boolean =
        synchronized(settingsLock) {
            if (mode !in NativeVocal.MODE_ORIGINAL..NativeVocal.MODE_ENHANCE ||
                !strength.isFinite()
            ) {
                return@synchronized false
            }
            vocalMode = mode
            vocalStrength = strength.coerceIn(0f, 1f)
            sessionRef.get()?.setVocal(vocalMode, vocalStrength) ?: false
        }

    override fun setHeadphoneEq(
        enabled: Boolean,
        profile: Int,
        strength: Float,
    ): Boolean = synchronized(settingsLock) {
        if (profile !in NativeHeadphoneEq.PROFILES.indices || !strength.isFinite()) {
            return@synchronized false
        }
        headphoneEnabled = enabled
        headphoneProfile = profile
        headphoneStrength = strength.coerceIn(0f, 1f)
        sessionRef.get()?.setHeadphoneEq(
            headphoneEnabled, headphoneProfile, headphoneStrength,
        ) ?: false
    }

    override fun setCrossfeed(strength: Float): Boolean =
        synchronized(settingsLock) {
            if (!strength.isFinite()) return@synchronized false
            crossfeedStrength = strength.coerceIn(0f, 1f)
            sessionRef.get()?.setCrossfeed(crossfeedStrength) ?: false
        }

    override fun setOrbit8d(
        enabled: Boolean,
        speedHz: Float,
        strength: Float,
    ): Boolean = synchronized(settingsLock) {
        if (!speedHz.isFinite() || !strength.isFinite()) return@synchronized false
        orbit8dEnabled = enabled
        orbit8dSpeed = speedHz.coerceIn(
            NativeOrbit8d.MIN_SPEED_HZ, NativeOrbit8d.MAX_SPEED_HZ,
        )
        orbit8dStrength = strength.coerceIn(0f, 1f)
        sessionRef.get()?.setOrbit8d(
            orbit8dEnabled, orbit8dSpeed, orbit8dStrength,
        ) ?: false
    }

    override fun analyzeStereo(): AnalyzerSnapshot? =
        sessionRef.get()?.analyzeStereo()

    override fun setRestore(
        declipEnabled: Boolean,
        declipStrength: Float,
        denoiseEnabled: Boolean,
        denoiseStrength: Float,
    ): Boolean = synchronized(settingsLock) {
        if (!declipStrength.isFinite() || !denoiseStrength.isFinite()) {
            return@synchronized false
        }
        this.declipEnabled = declipEnabled
        this.declipStrength = declipStrength.coerceIn(0f, 1f)
        this.denoiseEnabled = denoiseEnabled
        this.denoiseStrength = denoiseStrength.coerceIn(0f, 1f)
        sessionRef.get()?.setRestore(
            this.declipEnabled, this.declipStrength,
            this.denoiseEnabled, this.denoiseStrength,
        ) ?: false
    }

    override fun setMultiband(
        enabled: Boolean,
        params: NativeMultiband.Params,
    ): Boolean = synchronized(settingsLock) {
        multibandEnabled = enabled
        multibandParams = params.normalized()
        sessionRef.get()?.setMultiband(multibandEnabled, multibandParams) ?: false
    }

    override fun setExpander(
        enabled: Boolean,
        params: NativeExpander.Params,
    ): Boolean = synchronized(settingsLock) {
        expanderEnabled = enabled
        expanderParams = params.normalized()
        sessionRef.get()?.setExpander(expanderEnabled, expanderParams) ?: false
    }

    override fun setRoomEq(
        enabled: Boolean,
        gainsDb: FloatArray,
    ): Boolean = synchronized(settingsLock) {
        roomEqEnabled = enabled
        roomEqGains = FloatArray(31) { index ->
            NativeValidate.clampFinite(
                gainsDb.getOrNull(index) ?: 0f, -12f, 6f, 0f,
            )
        }
        sessionRef.get()?.setRoomEq(roomEqEnabled, roomEqGains) ?: false
    }

    override fun loudnessSnapshot(): NativeLoudness.Snapshot? =
        sessionRef.get()?.loudnessSnapshot()

    override fun losslessReport(): NativeLossless.Report =
        sessionRef.get()?.losslessReport() ?: NativeLossless.Report.UNKNOWN

    override fun resetAnalysis(): Boolean =
        sessionRef.get()?.resetAnalysis() ?: false

    override fun flush(): Boolean {
        if (closed.get()) return false
        if (fedBlocks.get() == 0L) return isReady
        synchronized(settingsLock) {
            if (closed.get()) return false
            if (fedBlocks.get() == 0L) return isReady
            val fresh = NativeAudioSession(
                sampleRate = sampleRate,
                channels = channels,
                fftSize = NativeAudioBridge.FFT_SIZE,
                binCount = NativeAudioBridge.BIN_COUNT,
            )
            if (!fresh.isReady) {
                // 新会话建不起来就保留旧会话（状态虽旧但能出声），如实返回失败
                fresh.close()
                return false
            }
            replaySettings(fresh)
            val old = sessionRef.getAndSet(fresh)
            fedBlocks.set(0L)
            // 旧会话 close 会等在途 feed 退出，不会撞悬空指针
            old?.close()
            return true
        }
    }

    /** 把缓存设置重放到新会话；逐项隔离，一项失败不挡其它项 */
    private fun replaySettings(session: NativeAudioSession) {
        runCatching { session.setEq(eqEnabled, eqBands, eqGains) }
        // 人声重放：mode=0 时新会话不建内核（回到零延迟）；非 0 立即常驻
        runCatching { session.setVocal(vocalMode, vocalStrength) }
        runCatching { session.setMultiband(multibandEnabled, multibandParams) }
        runCatching { session.setExpander(expanderEnabled, expanderParams) }
        // 房间校正重放：关着时新会话不建内核（零成本）
        runCatching { session.setRoomEq(roomEqEnabled, roomEqGains) }
        runCatching {
            session.setHeadphoneEq(headphoneEnabled, headphoneProfile, headphoneStrength)
        }
        runCatching { session.setCrossfeed(crossfeedStrength) }
        runCatching { session.setOrbit8d(orbit8dEnabled, orbit8dSpeed, orbit8dStrength) }
        // 修复重放：两项都关时新会话不建内核（回到零延迟）；任一开立即常驻
        runCatching {
            session.setRestore(
                declipEnabled, declipStrength, denoiseEnabled, denoiseStrength,
            )
        }
        runCatching { session.setVinyl(vinylEnabled, vinylAmount, vinylTube, vinylNoise, vinylWow) }
        runCatching { session.setSurround(surroundMode, surroundAmount, surroundSpeed) }
        irWav?.let { wav -> runCatching { session.loadIr(wav) } }
        runCatching { session.setReverb(reverbPreset, reverbWet) }
        runCatching { session.setReverbMix(reverbDry, reverbWetGain) }
        if (hrtfRequested) {
            val ok = runCatching { session.setHrtf(true) }.getOrDefault(false)
            if (ok) hrtfListener?.let { runCatching { session.setHrtfListener(it) } }
        }
    }

    override fun setEq(enabled: Boolean, bands: Int, gainsDb: FloatArray): Boolean =
        synchronized(settingsLock) {
            eqEnabled = enabled
            eqBands = bands
            eqGains = NativeValidate.sanitizeGains31(gainsDb)
            sessionRef.get()?.setEq(enabled, bands, eqGains) ?: false
        }

    override fun setVinyl(
        enabled: Boolean,
        amount: Float,
        tube: Boolean,
        noise: Boolean,
        wow: Boolean,
    ): Boolean = synchronized(settingsLock) {
        vinylEnabled = enabled
        vinylAmount = NativeValidate.clampFinite(
            amount, 0f, 1f, NativeValidate.DEFAULT_VINYL_AMOUNT,
        )
        vinylTube = tube
        vinylNoise = noise
        vinylWow = wow
        sessionRef.get()?.setVinyl(enabled, vinylAmount, tube, noise, wow) ?: false
    }

    override fun setSurround(mode: Int, amount: Float, speedHz: Float): Boolean =
        synchronized(settingsLock) {
            surroundMode = mode.coerceIn(0, 3)
            surroundAmount = NativeValidate.clampFinite(
                amount, 0f, 1f, NativeValidate.DEFAULT_SURROUND_AMOUNT,
            )
            surroundSpeed = NativeValidate.clampFinite(
                speedHz, 0.02f, 0.6f, NativeValidate.DEFAULT_SURROUND_SPEED_HZ,
            )
            sessionRef.get()?.setSurround(surroundMode, surroundAmount, surroundSpeed) ?: false
        }

    override fun setReverb(preset: Int, wet: Float): Boolean =
        synchronized(settingsLock) {
            reverbPreset = preset.coerceIn(0, NativeValidate.MAX_REVERB_PRESET)
            reverbWet = NativeValidate.clampFinite(
                wet, 0f, 1f, NativeValidate.DEFAULT_REVERB_WET,
            )
            sessionRef.get()?.setReverb(reverbPreset, reverbWet) ?: false
        }

    override fun setReverbMix(dry: Float, wetGain: Float): Boolean =
        synchronized(settingsLock) {
            reverbDry = NativeValidate.clampFinite(
                dry, 0f, 2f, NativeValidate.DEFAULT_REVERB_DRY,
            )
            reverbWetGain = NativeValidate.clampFinite(
                wetGain, 0f, NativeValidate.MAX_REVERB_WET_GAIN,
                NativeValidate.DEFAULT_REVERB_WET_GAIN,
            )
            sessionRef.get()?.setReverbMix(reverbDry, reverbWetGain) ?: false
        }

    override fun loadIr(wav: ByteArray): Boolean {
        if (wav.isEmpty()) return false
        return synchronized(settingsLock) {
            irWav = wav
            sessionRef.get()?.loadIr(wav) ?: false
        }
    }

    override fun setHrtf(enabled: Boolean): Boolean =
        synchronized(settingsLock) {
            hrtfRequested = enabled
            sessionRef.get()?.setHrtf(enabled) ?: false
        }

    override fun setHrtfListener(values: FloatArray): Boolean {
        if (!NativeValidate.isValidListener(values)) return false
        return synchronized(settingsLock) {
            val copy = values.copyOf(9)
            hrtfListener = copy
            sessionRef.get()?.setHrtfListener(copy) ?: false
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        sessionRef.getAndSet(null)?.close()
    }

    companion object {
        /** 人声强度默认：伴奏拉满易挖空，0.8 留一点中置乐器 */
        const val DEFAULT_VOCAL_STRENGTH = 0.8f
    }
}
