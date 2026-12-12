package com.yieyu.core.nativebridge

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * ExoPlayer 音频管线里的抽头（第三版）。
 *
 * ## 前两版为什么不行
 * 第一版把「频谱分析」和「主增益」混在一起，增益被恢复成 0 时整首歌被乘成静音；
 * 第二版修了增益，但**FFT 仍然在音频回调里通过 JNI 同步执行**，
 * 而且 `NativeAudioBridge` 的类初始化（System.loadLibrary）也是在音频线程上
 * 第一次触发的 —— 这足以把音频回调卡死。
 *
 * ## 这一版的做法（照抄老项目 VisualizerTap 的架构）
 * - 音频线程只做一件事：把这块 PCM 交给 [SoundTap]（C 侧：memcpy + 环形缓冲入队）
 * - FFT 由 UI 线程调 [analyze] 来取，音频线程完全不碰
 * - 抽头不可用 / 未配置 / 抛异常 → 一律退化为**Kotlin 侧字节直传**，
 *   这条回退路径不依赖任何 native 代码，保证"抽头永远吃不掉声音"
 *
 * ## 并发与熔断
 * - tap 引用原子交换；setter 的"存值+下发"与 configure 的"重放+发布"
 *   用同一把锁串行化，换歌重建时设置不会丢；音频线程不拿这把锁。
 * - feed 抛异常/连续失败 = 熔断直传，但**只熔断约 2 秒音频后自动重试**，
 *   任一 setter 下发也立即重试：旧实现熔断到下次 configure（同格式切歌
 *   不重 configure），一次瞬时故障让 EQ/混响整场静默失效、UI 还显示开着，
 *   是真机「EQ 和卷积不起作用」的共同失效路径。
 * - analyze 异常单独熔断分析路径，不连累播放；configure 新 tap 全部重置。
 * - 熔断状态只留在本处理器内部（[broken]/[analysisBroken]），不做运行时统计外写。
 */
class SpectrumAudioProcessor(
    /**
     * 抽头工厂。默认 null 表示"按需创建 C 侧会话"。
     * 单测里注入假实现，就能在纯 JVM 上验证"不碰样本"这条硬保证。
     */
    private val tapFactory: (sampleRate: Int, channels: Int) -> SoundTap? = { rate, channels ->
        if (NativeAudioBridge.isUsable) NativeSoundTap(rate, channels) else null
    },
) : BaseAudioProcessor() {

    /** 主增益（只在 applyGain 打开时生效）；非有限回退 1.0，钳到合法区间 */
    @Volatile
    var gain: Float = 1f
        set(value) {
            field = sanitizeGain(value)
        }

    /** 当前这块是否允许改样本。默认 false：频谱只"看"不改。 */
    @Volatile
    var allowSampleModification: Boolean = false

    /**
     * USB DAC 直通旁路：整块逐字节复制，连分析都不喂。
     * 关键在 24bit/Float：正常路径会转 PCM16 走效果链再转回（低 8 位被截），
     * 直通时必须原样透传，否则"bit-perfect"是假的。代价是频谱/波形/
     * 响度分析在直通期间冻结，界面如实标注。
     */
    @Volatile
    var bypassEffects: Boolean = false

    /** R128 响度快照（增益前原始输入）；null = 不可用，调用方冻结增益 */
    fun loudnessSnapshot(): NativeLoudness.Snapshot? =
        tapRef.get()?.loudnessSnapshot()

    /** 假无损判决；抽头不可用返回 UNKNOWN（已分析 0 秒，如实显示） */
    fun losslessReport(): NativeLossless.Report =
        tapRef.get()?.losslessReport() ?: NativeLossless.Report.UNKNOWN

    /** 清空响度/假无损累积（切歌/seek 时播放器调） */
    fun resetAnalysis() {
        tapRef.get()?.let { tap -> runIsolated { tap.resetAnalysis() } }
    }

    // ---- BPM + 调性（本处理器持有，不进 C 会话；与波形同理由）----
    // 喂处理前原始输入（本处理器在 Sonic 之前，倍速/变调不污染估计）。
    // 缓存命中时播放器关累积：只跑 onset 脉冲，不重复算 BPM/调性。

    private val tempoKeyRef = AtomicReference<NativeTempoKey?>(null)

    /** 存储的累积开关（settingsLock 内）：configure 建内核时据此下发 */
    private var tempoKeyAccumulation = true

    /** BPM/调性快照（非音频线程低频调，如 1Hz）；不可用返回 UNKNOWN */
    fun tempoKeySnapshot(): NativeTempoKey.Snapshot =
        tempoKeyRef.get()?.let { core ->
            runIsolated { core.snapshot() }
        } ?: NativeTempoKey.Snapshot.UNKNOWN

    /** 节拍脉冲当前值 0..1（频谱节拍里取，20fps 有界）；无 onset 恒 0 */
    fun beatPulse(): Float =
        tempoKeyRef.get()?.let { core -> runIsolated { core.beatPulse() } } ?: 0f

    /** 短时色度 12 维（和弦估计 2Hz 取）；不可用返回 null，如实未识别 */
    fun chromaSnapshot(): FloatArray? =
        tempoKeyRef.get()?.let { core ->
            runIsolated { core.chromaSnapshot() }
        }

    /** 清空 BPM/调性累积（切歌时播放器调；seek 不清，数据越多越准） */
    fun resetTempoKey() {
        tempoKeyRef.get()?.let { core -> runIsolated { core.reset() } }
    }

    /** 缓存命中关累积（只留脉冲）；未命中打开并配合 resetTempoKey */
    fun setTempoKeyAccumulation(enabled: Boolean) {
        synchronized(settingsLock) {
            tempoKeyAccumulation = enabled
            tempoKeyRef.get()?.let { core ->
                runIsolated { core.setAccumulationEnabled(enabled) }
            }
        }
    }

    /** 音频线程：原始样本喂 BPM/调性内核；失败只丢分析，不连累播放 */
    private fun feedTempoKey(input: ByteBuffer, offsetBytes: Int, lengthBytes: Int) {
        val core = tempoKeyRef.get() ?: return
        try {
            core.feed(input, offsetBytes, lengthBytes)
        } catch (e: LinkageError) {
            // 缺符号只丢 BPM/调性，不熔断播放链
        } catch (e: RuntimeException) {
            // 同上
        }
    }

    /** configure 后保证内核格式匹配；同格式不重建（保已累积数据） */
    private fun ensureTempoKey(sampleRate: Int, channels: Int) {
        val current = tempoKeyRef.get()
        if (current != null && current.isReady &&
            current.sampleRate == sampleRate && current.channels == channels
        ) {
            return
        }
        val fresh = NativeTempoKey(sampleRate, channels)
        if (!fresh.isReady) {
            fresh.close()
            tempoKeyRef.getAndSet(null)?.let { runIsolated { it.close() } }
            return
        }
        runIsolated { fresh.setAccumulationEnabled(tempoKeyAccumulation) }
        tempoKeyRef.getAndSet(fresh)?.let { runIsolated { it.close() } }
    }

    /**
     * 人声：mode 0=原唱 1=伴奏 2=人声增强，strength 0..1。
     * 存值+下发与 configure 重放同锁，换歌重建会话不丢；
     * 延迟取舍（未启用零延迟/启用后常驻 46ms）见 audio_engine.h。
     */
    fun setVocal(mode: Int, strength: Float) {
        synchronized(settingsLock) {
            vocalMode = mode.coerceIn(
                NativeVocal.MODE_ORIGINAL,
                NativeVocal.MODE_ENHANCE,
            )
            vocalStrength = NativeValidate.clampFinite(
                strength, 0f, 1f, NativeSoundTap.DEFAULT_VOCAL_STRENGTH,
            )
            tapRef.get()?.let { tap ->
                applyToTap(tap) { it.setVocal(vocalMode, vocalStrength) }
        applyToTap(tap) { it.setMultiband(multibandEnabled, multibandParams) }
            }
        }
    }

    /**
     * 耳机校正 EQ：型号 id 见 [NativeHeadphoneEq.PROFILES]，强度 0..1。
     * 存值+下发与 configure 重放同锁，换歌重建会话不丢。
     */
    fun setHeadphoneEq(enabled: Boolean, profile: Int, strength: Float) {
        synchronized(settingsLock) {
            headphoneEnabled = enabled
            headphoneProfile = profile.coerceIn(
                0, NativeHeadphoneEq.PROFILES.lastIndex,
            )
            headphoneStrength = NativeValidate.clampFinite(strength, 0f, 1f, 1f)
            tapRef.get()?.let { tap ->
                applyToTap(tap) {
                    it.setHeadphoneEq(
                        headphoneEnabled, headphoneProfile, headphoneStrength,
                    )
                }
            }
        }
    }

    /** 修复（去削波+降噪）两项开关+强度；存值+下发同锁，重建不丢 */
    fun setRestore(
        declipEnabled: Boolean,
        declipStrength: Float,
        denoiseEnabled: Boolean,
        denoiseStrength: Float,
    ) {
        synchronized(settingsLock) {
            this.declipEnabled = declipEnabled
            this.declipStrength = NativeValidate.clampFinite(
                declipStrength, 0f, 1f, NativeRestore.DEFAULT_DECLIP_STRENGTH,
            )
            this.denoiseEnabled = denoiseEnabled
            this.denoiseStrength = NativeValidate.clampFinite(
                denoiseStrength, 0f, 1f, NativeRestore.DEFAULT_DENOISE_STRENGTH,
            )
            tapRef.get()?.let { tap ->
                applyToTap(tap) {
                    it.setRestore(
                        this.declipEnabled, this.declipStrength,
                        this.denoiseEnabled, this.denoiseStrength,
                    )
                }
            }
        }
    }

    /** Crossfeed 串音强度 0..1（0 = 关）；存值+下发同锁，重建不丢 */
    fun setCrossfeed(strength: Float) {
        synchronized(settingsLock) {
            crossfeedStrength = NativeValidate.clampFinite(strength, 0f, 1f, 0f)
            tapRef.get()?.let { tap ->
                applyToTap(tap) { it.setCrossfeed(crossfeedStrength) }
        applyToTap(tap) {
            it.setRestore(
                declipEnabled, declipStrength, denoiseEnabled, denoiseStrength,
            )
        }
            }
        }
    }

    /**
     * 8D 旋转：开关 + 速度 Hz + 强度。存值+下发与 configure 重放
     * 同锁，换歌重建不丢；关掉后内核强度平滑归零逐字节直通。
     */
    fun setOrbit8d(enabled: Boolean, speedHz: Float, strength: Float) {
        synchronized(settingsLock) {
            orbit8dEnabled = enabled
            orbit8dSpeed = NativeValidate.clampFinite(
                speedHz,
                NativeOrbit8d.MIN_SPEED_HZ,
                NativeOrbit8d.MAX_SPEED_HZ,
                NativeOrbit8d.DEFAULT_SPEED_HZ,
            )
            orbit8dStrength = NativeValidate.clampFinite(
                strength, 0f, 1f, NativeOrbit8d.DEFAULT_STRENGTH,
            )
            tapRef.get()?.let { tap ->
                applyToTap(tap) {
                    it.setOrbit8d(orbit8dEnabled, orbit8dSpeed, orbit8dStrength)
                }
            }
        }
    }

    /**
     * 相位/电平分析快照（分析仪 UI 线程节流约 15fps 调）；
     * 无新数据/抽头不可用返回 null，调用方保留上一帧。
     */
    fun analyzeStereo(): AnalyzerSnapshot? =
        tapRef.get()?.let { tap -> runIsolated { tap.analyzeStereo() } }

    /**
     * 四段压缩 + 激励器。存值+下发与 configure 重放同锁，换歌重建不丢；
     * 关闭时会话完全不调用内核（逐字节直通、零延迟）。
     */
    fun setMultiband(enabled: Boolean, params: NativeMultiband.Params) {
        synchronized(settingsLock) {
            multibandEnabled = enabled
            multibandParams = params.normalized()
            tapRef.get()?.let { tap ->
                applyToTap(tap) { it.setMultiband(multibandEnabled, multibandParams) }
            }
        }
    }

    /**
     * 动态范围扩展器（EQ 后、多段压缩前）。存值+下发与 configure
     * 重放同锁，换歌重建不丢；关闭时会话完全不调用内核（逐字节直通）。
     */
    fun setExpander(enabled: Boolean, params: NativeExpander.Params) {
        synchronized(settingsLock) {
            expanderEnabled = enabled
            expanderParams = params.normalized()
            tapRef.get()?.let { tap ->
                applyToTap(tap) { it.setExpander(expanderEnabled, expanderParams) }
            }
        }
    }

    /**
     * 房间声学修正 EQ（链尾 31 段校正曲线）。存值+下发同锁，
     * 换歌重建不丢；增益钳在 -12..+6dB（防爆音限幅）。
     */
    fun setRoomEq(enabled: Boolean, gainsDb: FloatArray) {
        synchronized(settingsLock) {
            roomEqEnabled = enabled
            roomEqGains = FloatArray(31) { index ->
                NativeValidate.clampFinite(
                    gainsDb.getOrNull(index) ?: 0f, -12f, 6f, 0f,
                )
            }
            tapRef.get()?.let { tap ->
                applyToTap(tap) { it.setRoomEq(roomEqEnabled, roomEqGains) }
            }
        }
    }

    // ---- 波形 + 首尾静音（本处理器持有，不进 C 会话）----
    // 为什么在这里：波形/静音要整曲绝对帧位置，会话只知"块"。
    // 本处理器在 Media3 链中位于 Sonic（倍速/变调）**之前**
    // （DefaultAudioProcessorChain: 自定义处理器 → SilenceSkipping → Sonic），
    // queueInput 拿到的是源帧，计数即源位置，倍速不污染波形落桶。
    // 位置推算：播放器切歌/seek 时 setWaveformTarget 给锚点，flush 后
    // 首块从锚点起数，之后逐块累加帧数。无缝切歌时下一首的头几块可能
    // 在 transition 回调前就喂进来，边界桶会有少量串扰（见 AUDIO-CORE.md）。

    /** 一对波形/静音内核 + 建它们的格式；原子交换，音频线程只读引用 */
    private class WaveformPair(
        val waveform: NativeWaveform,
        val silence: NativeSilence,
        val sampleRate: Int,
        val channels: Int,
        val durationMs: Long,
    )

    private val waveformRef = AtomicReference<WaveformPair?>(null)

    /** 下一块第一帧的绝对帧位置（音频线程推进，锚点到达时重置） */
    private val nextWaveformFrame = AtomicLong(0L)
    private val waveformAnchorFrame = AtomicLong(0L)
    private val waveformAnchorPending = AtomicBoolean(false)

    // 存储的目标（settingsLock 内）：configure 拿到格式后据此建内核
    private var waveformDurationMs: Long = 0L
    private var waveformAnchorMs: Long = 0L

    /**
     * 设定波形/静音目标。播放器切歌（[reset]=true，丢弃上一首已测数据）
     * 与 seek（[reset]=false，保留已测、只改锚点）时调用；
     * [durationMs]<=0 = 时长未知，先清空，等拿到真实时长再设。
     * 锚点在 flush 后首块生效（seek 的 flush 与本调用先后都安全：
     * 两边都只置 pending 标志，首块统一从锚点起数）。
     */
    fun setWaveformTarget(durationMs: Long, anchorMs: Long, reset: Boolean = false) {
        synchronized(settingsLock) {
            waveformDurationMs = durationMs.coerceAtLeast(0L)
            waveformAnchorMs = anchorMs.coerceAtLeast(0L)
            val current = waveformRef.get()
            val rate = configuredSampleRate
            val channels = configuredChannels
            val rebuild = reset || waveformDurationMs <= 0L || current == null ||
                current.durationMs != waveformDurationMs ||
                current.sampleRate != rate || current.channels != channels
            if (rebuild) {
                val fresh = if (waveformDurationMs > 0L && rate > 0 && channels > 0) {
                    buildWaveformPair(waveformDurationMs, rate, channels)
                } else {
                    null
                }
                waveformRef.getAndSet(fresh)?.let { closeWaveformPair(it) }
            }
            if (rate > 0) {
                waveformAnchorFrame.set(waveformAnchorMs * rate / 1000L)
            }
            waveformAnchorPending.set(true)
        }
    }

    private fun buildWaveformPair(
        durationMs: Long,
        sampleRate: Int,
        channels: Int,
    ): WaveformPair? {
        val totalFrames = durationMs * sampleRate / 1000L
        if (totalFrames <= 0L) return null
        val waveform = NativeWaveform(
            totalFrames = totalFrames,
            bucketCount = NativeWaveform.DEFAULT_BUCKET_COUNT,
            channels = channels,
        )
        val silence = NativeSilence(
            totalFrames = totalFrames,
            sampleRate = sampleRate,
            channels = channels,
        )
        if (!waveform.isReady || !silence.isReady) {
            // 建不起来如实没有波形（进度条回退细轨），不画假波形
            waveform.close()
            silence.close()
            return null
        }
        return WaveformPair(waveform, silence, sampleRate, channels, durationMs)
    }

    private fun closeWaveformPair(pair: WaveformPair) {
        runIsolated { pair.waveform.close() }
        runIsolated { pair.silence.close() }
    }

    /** 波形快照（UI 线程低频调，如 1Hz）；null = 无目标/不可用 */
    fun waveformSnapshot(): WaveformSnapshot? =
        waveformRef.get()?.waveform?.snapshot()

    /** 首尾静音（ms）：null = 该端还没测到（未知，不是 0） */
    data class SilenceTrimMs(val headEndMs: Long?, val tailStartMs: Long?)

    fun silenceTrimMs(): SilenceTrimMs? {
        val pair = waveformRef.get() ?: return null
        val snap = pair.silence.snapshot() ?: return null
        fun frameToMs(frame: Long?): Long? =
            frame?.let { it * 1000L / pair.sampleRate }
        return SilenceTrimMs(
            headEndMs = frameToMs(snap.headSilenceEndFrame),
            tailStartMs = frameToMs(snap.tailSilenceStartFrame),
        )
    }

    /** 音频线程：原始样本喂波形/静音（增益/效果前，与响度同口径） */
    private fun feedWaveform(input: ByteBuffer, offsetBytes: Int, lengthBytes: Int) {
        val pair = waveformRef.get() ?: return
        val frameBytes = pair.channels * 2
        if (frameBytes <= 0 || lengthBytes % frameBytes != 0) return
        if (waveformAnchorPending.compareAndSet(true, false)) {
            nextWaveformFrame.set(waveformAnchorFrame.get())
        }
        val startFrame = nextWaveformFrame.get()
        // 内核 feed 自带缓冲校验与句柄守卫；失败只丢这一块的波形，不连累播放
        try {
            pair.waveform.feed(input, offsetBytes, lengthBytes, startFrame)
            pair.silence.feed(input, offsetBytes, lengthBytes, startFrame)
        } catch (e: LinkageError) {
            // 波形缺符号只丢波形，不熔断播放链
        } catch (e: RuntimeException) {
            // 同上
        }
        nextWaveformFrame.set(startFrame + lengthBytes / frameBytes)
    }

    private val tapRef = AtomicReference<SoundTap?>(null)

    /** 串行化 setter 存值+下发 与 configure 重放+发布；音频线程不参与 */
    private val settingsLock = Any()

    @Volatile
    private var configuredChannels: Int = 0

    @Volatile
    private var configuredSampleRate: Int = 0

    @Volatile
    private var configuredEncoding: Int = C.ENCODING_PCM_16BIT

    /** 效果链当前是否真的在处理（UI 如实显示用）：tap 就绪且未熔断 */
    val effectsAvailable: Boolean
        get() = configuredChannels > 0 && !broken.get() &&
            tapRef.get()?.isReady == true

    private var vocalMode: Int = NativeVocal.MODE_ORIGINAL
    private var vocalStrength: Float = NativeSoundTap.DEFAULT_VOCAL_STRENGTH
    private var multibandEnabled: Boolean = false
    private var multibandParams: NativeMultiband.Params = NativeMultiband.Params()
    private var expanderEnabled: Boolean = false
    private var expanderParams: NativeExpander.Params = NativeExpander.Params()
    private var roomEqEnabled: Boolean = false
    private var roomEqGains: FloatArray = FloatArray(31)
    private var headphoneEnabled: Boolean = false
    private var headphoneProfile: Int = 0
    private var headphoneStrength: Float = 1f
    private var crossfeedStrength: Float = 0f
    private var orbit8dEnabled: Boolean = false
    private var orbit8dSpeed: Float = NativeOrbit8d.DEFAULT_SPEED_HZ
    private var orbit8dStrength: Float = NativeOrbit8d.DEFAULT_STRENGTH
    private var declipEnabled: Boolean = false
    private var declipStrength: Float = NativeRestore.DEFAULT_DECLIP_STRENGTH
    private var denoiseEnabled: Boolean = false
    private var denoiseStrength: Float = NativeRestore.DEFAULT_DENOISE_STRENGTH

    // ---- 存储的设置（换歌重建会话后重放）；读写都在 settingsLock 内 ----
    private var vinylEnabled: Boolean = false
    private var vinylAmount: Float = NativeValidate.DEFAULT_VINYL_AMOUNT
    private var vinylTube: Boolean = true
    private var vinylNoise: Boolean = true
    private var vinylWow: Boolean = true

    private var reverbPreset: Int = 0
    private var reverbWet: Float = NativeValidate.DEFAULT_REVERB_WET
    /** 原声音量（0~1）与效果音量上限（0~2.4），对应老项目的双推子 */
    private var reverbDry: Float = NativeValidate.DEFAULT_REVERB_DRY
    private var reverbWetGain: Float = NativeValidate.DEFAULT_REVERB_WET_GAIN

    /**
     * 已装载的 IR。必须在对象里留住：
     * 换歌会重建会话，重建后要重新装一次，否则混响会悄悄退回算法内核。
     */
    private var irWav: ByteArray? = null

    private var surroundMode: Int = 0
    private var surroundAmount: Float = NativeValidate.DEFAULT_SURROUND_AMOUNT
    private var surroundSpeed: Float = NativeValidate.DEFAULT_SURROUND_SPEED_HZ

    /** 头追空间音频：换歌会重建会话，所以请求值与可用性都要记住并重放 */
    @Volatile
    private var hrtfRequested: Boolean = false

    /** 最近一次朝向；没收到过就不发（避免把声场甩到默认以外的方向） */
    private var hrtfListener: FloatArray? = null

    /** 上一次 setHrtf 的真实结果（UI 用：不可用时必须显示"不可用"） */
    @Volatile
    var hrtfAvailable: Boolean = false
        private set

    private var eqEnabled: Boolean = false
    private var eqGains: FloatArray = FloatArray(31)

    /** 保险丝：抽头异常后退化直传，冷却帧数走完自动重试（见类注释） */
    private val broken = AtomicBoolean(false)
    private val brokenCooldownFrames = AtomicLong(0L)
    private val consecutiveFeedFailures = AtomicInteger(0)

    /** 分析路径（analyze）单独熔断，不连累播放 */
    private val analysisBroken = AtomicBoolean(false)
    private val consecutiveAnalysisFailures = AtomicInteger(0)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        // PCM16 直通 native；Float/24bit 先转 PCM16 处理再转回——
        // 旧实现只认 PCM16，解码器输出 Float 的曲目整条效果链被旁路
        val supported = inputAudioFormat.encoding in SUPPORTED_ENCODINGS &&
            inputAudioFormat.channelCount in 1..2 &&
            inputAudioFormat.sampleRate > 0
        if (!supported) {
            // 不支持格式：关掉旧 tap 并清状态，不能留着被 setter 误用/泄漏
            val old = synchronized(settingsLock) {
                waveformRef.getAndSet(null)?.let { closeWaveformPair(it) }
                tempoKeyRef.getAndSet(null)?.let { runIsolated { it.close() } }
                tapRef.getAndSet(null)
            }
            closeQuietly(old)
            configuredChannels = 0
            configuredSampleRate = 0
            hrtfAvailable = false
            clearBrokenState()
            return AudioProcessor.AudioFormat.NOT_SET
        }

        val newTap = try {
            tapFactory(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        } catch (e: LinkageError) {
            null
        } catch (e: RuntimeException) {
            null
        }

        val old: SoundTap?
        synchronized(settingsLock) {
            // 先重放全部设置（含 HRTF）再发布，音频线程不会看到半配置的 tap；
            // setter 与这里同锁，存值不会在重放窗口里丢失
            if (newTap != null) replaySettings(newTap)
            old = tapRef.getAndSet(newTap)
            configuredChannels = inputAudioFormat.channelCount
            configuredSampleRate = inputAudioFormat.sampleRate
            configuredEncoding = inputAudioFormat.encoding
            // 格式（重）确定后按存储目标建/换波形内核：切歌先设目标、
            // configure 后到时靠这里补建；同格式同曲不重建（保已测数据）
            val pair = waveformRef.get()
            if (waveformDurationMs > 0L &&
                (pair == null || pair.sampleRate != configuredSampleRate ||
                    pair.channels != configuredChannels ||
                    pair.durationMs != waveformDurationMs)
            ) {
                val fresh = buildWaveformPair(
                    waveformDurationMs,
                    configuredSampleRate,
                    configuredChannels,
                )
                waveformRef.getAndSet(fresh)?.let { closeWaveformPair(it) }
                waveformAnchorFrame.set(
                    waveformAnchorMs * configuredSampleRate / 1000L,
                )
                waveformAnchorPending.set(true)
            }
            // BPM/调性内核同理：格式变了才重建（旧累积作废，如实重测）
            ensureTempoKey(configuredSampleRate, configuredChannels)
        }
        closeQuietly(old)

        clearBrokenState()
        return inputAudioFormat
    }

    /** 把存储的全部设置重放到新 tap，逐项隔离：一项抛异常不挡其它项、不穿出 configure */
    private fun replaySettings(tap: SoundTap) {
        applyToTap(tap) { it.setEq(eqEnabled, 31, eqGains) }
        applyToTap(tap) { it.setVocal(vocalMode, vocalStrength) }
        applyToTap(tap) { it.setMultiband(multibandEnabled, multibandParams) }
        applyToTap(tap) { it.setExpander(expanderEnabled, expanderParams) }
        applyToTap(tap) { it.setRoomEq(roomEqEnabled, roomEqGains) }
        applyToTap(tap) {
            it.setHeadphoneEq(headphoneEnabled, headphoneProfile, headphoneStrength)
        }
        applyToTap(tap) { it.setOrbit8d(orbit8dEnabled, orbit8dSpeed, orbit8dStrength) }
        applyToTap(tap) { it.setCrossfeed(crossfeedStrength) }
        applyToTap(tap) {
            it.setVinyl(vinylEnabled, vinylAmount, vinylTube, vinylNoise, vinylWow)
        }
        applyToTap(tap) { it.setSurround(surroundMode, surroundAmount, surroundSpeed) }
        // 换歌重建会话后，IR 要重新装一次（否则混响默默退回算法内核）；失败是正常回退，不计数
        irWav?.let { wav -> runIsolated { tap.loadIr(wav) } }
        applyToTap(tap) { it.setReverb(reverbPreset, reverbWet) }
        applyToTap(tap) { it.setReverbMix(reverbDry, reverbWetGain) }
        // HRTF 同样要重放：旧实现漏了这步，换歌后假开着（available=true 实际已关）
        if (hrtfRequested) {
            val ok = runIsolated { tap.setHrtf(true) } ?: false
            hrtfAvailable = ok
            if (ok) {
                hrtfListener?.let { listener ->
                    applyToTap(tap) { it.setHrtfListener(listener) }
                }
            }
        } else {
            hrtfAvailable = false
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (bypassEffects) {
            val out = replaceOutputBuffer(inputBuffer.remaining())
            out.put(inputBuffer)
            out.flip()
            return
        }
        if (!inputBuffer.hasRemaining()) {
            replaceOutputBuffer(0).flip()
            return
        }
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        if (configuredEncoding == C.ENCODING_PCM_16BIT) {
            val byteCount = inputBuffer.remaining()
            val output = replaceOutputBuffer(byteCount)
                .order(ByteOrder.LITTLE_ENDIAN)
            processPcm16(inputBuffer, output)
            return
        }
        // Float/24bit：转 PCM16 走同一条效果链，再转回原格式输出。
        // scratch 只在容量不足时扩容，稳态音频线程零分配。
        val channels = configuredChannels
        if (channels <= 0) {
            val output = replaceOutputBuffer(inputBuffer.remaining())
            output.put(inputBuffer)
            output.flip()
            return
        }
        val bytesPerSample = if (configuredEncoding == C.ENCODING_PCM_FLOAT) 4 else 3
        val frames = inputBuffer.remaining() / (channels * bytesPerSample)
        if (frames <= 0) {
            replaceOutputBuffer(0).flip()
            inputBuffer.position(inputBuffer.limit())
            return
        }
        val pcmBytes = frames * channels * 2
        val scratchIn = ensureScratch(pcmBytes, isInput = true)
        val scratchOut = ensureScratch(pcmBytes, isInput = false)
        convertToPcm16(inputBuffer, scratchIn, frames * channels)
        scratchIn.flip()
        processPcm16(scratchIn, scratchOut)
        // processPcm16 已 flip scratchOut；转回原格式写进真输出
        val outBytes = frames * channels * bytesPerSample
        val output = replaceOutputBuffer(outBytes).order(ByteOrder.LITTLE_ENDIAN)
        convertFromPcm16(scratchOut, output, frames * channels)
        output.flip()
    }

    private var scratchIn: ByteBuffer? = null
    private var scratchOut: ByteBuffer? = null

    private fun ensureScratch(bytes: Int, isInput: Boolean): ByteBuffer {
        val current = if (isInput) scratchIn else scratchOut
        if (current != null && current.capacity() >= bytes) {
            current.clear()
            current.limit(bytes)
            return current
        }
        val fresh = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (isInput) scratchIn = fresh else scratchOut = fresh
        return fresh
    }

    private fun convertToPcm16(input: ByteBuffer, out: ByteBuffer, samples: Int) {
        val start = input.position()
        if (configuredEncoding == C.ENCODING_PCM_FLOAT) {
            for (i in 0 until samples) {
                val v = input.getFloat(start + i * 4)
                val clamped = if (v.isFinite()) v.coerceIn(-1f, 1f) else 0f
                out.putShort((clamped * 32767f).toInt().toShort())
            }
        } else { // PCM 24bit 小端
            for (i in 0 until samples) {
                val o = start + i * 3
                var v = (input.get(o).toInt() and 0xFF) or
                    ((input.get(o + 1).toInt() and 0xFF) shl 8) or
                    (input.get(o + 2).toInt() shl 16)
                out.putShort((v shr 8).toShort())
            }
        }
        input.position(input.limit())
    }

    private fun convertFromPcm16(input: ByteBuffer, out: ByteBuffer, samples: Int) {
        val start = input.position()
        if (configuredEncoding == C.ENCODING_PCM_FLOAT) {
            for (i in 0 until samples) {
                out.putFloat(input.getShort(start + i * 2) / 32768f)
            }
        } else {
            for (i in 0 until samples) {
                val v = input.getShort(start + i * 2).toInt() shl 8
                out.put((v and 0xFF).toByte())
                out.put(((v shr 8) and 0xFF).toByte())
                out.put(((v shr 16) and 0xFF).toByte())
            }
        }
    }

    /** PCM16 主处理：波形喂原始输入 + tap 效果链；失败字节直传，永不吃声 */
    private fun processPcm16(inputBuffer: ByteBuffer, output: ByteBuffer) {
        val byteCount = inputBuffer.remaining()
        feedWaveform(inputBuffer, inputBuffer.position(), byteCount)
        feedTempoKey(inputBuffer, inputBuffer.position(), byteCount)

        // 熔断冷却：走完约 2 秒音频自动重试，不等下次 configure
        if (broken.get()) {
            val frames = if (configuredChannels > 0) {
                byteCount / (configuredChannels * 2)
            } else {
                0
            }
            if (brokenCooldownFrames.addAndGet(-frames.toLong()) <= 0L) {
                broken.set(false)
                consecutiveFeedFailures.set(0)
            }
        }

        val current = tapRef.get()
        val frameBytes = configuredChannels * 2
        val canUseTap = !broken.get() && current != null && current.isReady &&
            inputBuffer.isDirect && output.isDirect &&
            frameBytes > 0 && byteCount % frameBytes == 0

        if (canUseTap && current != null) {
            val outputOffset = output.position()
            var threw = false
            val ok = try {
                current.feed(
                    input = inputBuffer,
                    inputOffset = inputBuffer.position(),
                    lengthBytes = byteCount,
                    output = output,
                    outputOffset = outputOffset,
                    gain = gain,
                    applyGain = allowSampleModification,
                )
            } catch (e: LinkageError) {
                threw = true
                fuseBroken()
                false
            } catch (e: RuntimeException) {
                threw = true
                fuseBroken()
                false
            }
            if (ok) {
                consecutiveFeedFailures.set(0)
                inputBuffer.position(inputBuffer.limit())
                // JNI 直接写内存不推进 position，少了这行输出为空缓冲=没声音
                output.position(outputOffset + byteCount)
                output.flip()
                return
            }
            if (!threw) {
                val failures = consecutiveFeedFailures.incrementAndGet()
                if (failures >= MAX_TRANSIENT_FEED_FAILURES) {
                    fuseBroken()
                }
            }
            output.position(outputOffset)
        }

        output.put(inputBuffer)
        output.flip()
    }

    /**
     * 设置味精（黑胶/胆机）。amount 0..1，NaN 回退默认。
     * 配置前设置会存下来，configure 时重放。
     */
    fun setVinyl(enabled: Boolean, amount: Float, tube: Boolean, noise: Boolean, wow: Boolean) {
        synchronized(settingsLock) {
            vinylEnabled = enabled
            vinylAmount = NativeValidate.clampFinite(
                amount, 0f, 1f, NativeValidate.DEFAULT_VINYL_AMOUNT,
            )
            vinylTube = tube
            vinylNoise = noise
            vinylWow = wow
            tapRef.get()?.let { tap ->
                applyToTap(tap) {
                    it.setVinyl(vinylEnabled, vinylAmount, vinylTube, vinylNoise, vinylWow)
                }
            }
        }
    }

    /**
     * 头追空间音频开关。
     * @return true = 真的可用（SDK 已链上并初始化成功）；false = 这轮不可用，
     *         UI 要如实显示"不可用"，不要假装打开了。无 tap 时先记请求，
     *         configure 建好 tap 后自动重放。
     */
    fun setHrtf(enabled: Boolean): Boolean {
        return synchronized(settingsLock) {
        hrtfRequested = enabled
        val tap = tapRef.get()
        if (!enabled) {
            hrtfAvailable = false
            if (tap != null) runIsolated { tap.setHrtf(false) }
            return false
        }
        if (tap == null) {
            hrtfAvailable = false
            return false
        }
        val ok = runIsolated { tap.setHrtf(true) } ?: false
        hrtfAvailable = ok
        if (ok) {
            hrtfListener?.let { listener ->
                applyToTap(tap) { it.setHrtfListener(listener) }
            }
        }
            ok
        }
    }

    /**
     * 头部朝向（传感器线程调用，频率可达 50~100Hz）。
     * 少于 9 个值或含非有限值直接拒绝（不补零发零向量）；未请求 HRTF 时丢弃。
     */
    fun setHrtfListener(values: FloatArray) {
        if (!hrtfRequested) return
        if (!NativeValidate.isValidListener(values)) return
        val copy = values.copyOf(9)
        synchronized(settingsLock) {
            hrtfListener = copy
            if (hrtfAvailable) {
                tapRef.get()?.let { tap ->
                    applyToTap(tap) { it.setHrtfListener(copy) }
                }
            }
        }
    }

    /**
     * 设置 31 段 EQ。关闭时 C 侧逐字节透传，打开后 EQ 在音频链路上生效。
     * 空 gainsDb = 全 0dB 清零；不足 31 补 0，超过截断，非有限段回退 0dB。
     */
    fun setEq(enabled: Boolean, gainsDb: FloatArray) {
        synchronized(settingsLock) {
            eqEnabled = enabled
            eqGains = NativeValidate.sanitizeGains31(gainsDb)
            tapRef.get()?.let { tap ->
                applyToTap(tap) { it.setEq(enabled, 31, eqGains) }
            }
        }
    }

    /**
     * 混响：preset 0=关（上限 13）；wet 0..1，NaN 回退默认；irWav 非空时先装 IR。
     * 装 IR 失败不影响出声——回退算法混响，界面上的说明会写明哪种在跑。
     */
    fun setReverb(preset: Int, wet: Float, wav: ByteArray? = null) {
        synchronized(settingsLock) {
            reverbPreset = preset.coerceIn(0, NativeValidate.MAX_REVERB_PRESET)
            reverbWet = NativeValidate.clampFinite(
                wet, 0f, 1f, NativeValidate.DEFAULT_REVERB_WET,
            )
            val tap = tapRef.get()
            if (wav != null) {
                irWav = wav
                if (tap != null) runIsolated { tap.loadIr(wav) }
            }
            if (tap != null) {
                applyToTap(tap) { it.setReverb(reverbPreset, reverbWet) }
            }
            // 混响量推子就是「效果音量」：0~100% 映射到 0~240%，原声音量单独保留
            reverbWetGain = reverbWet * 2.4f
            if (tap != null) {
                applyToTap(tap) { it.setReverbMix(reverbDry, reverbWetGain) }
            }
        }
    }

    /**
     * 干/湿双音量（老项目「原声音量 / 效果音量」）。
     * dry 0..2（NaN 回退 1.0），wetGain 0..3（NaN 回退 0.84）。
     * 拖动时要立刻听到变化，所以直接下发；没有 tap 时只记下来，等 configure 再补。
     */
    fun setReverbMix(dry: Float, wetGain: Float) {
        synchronized(settingsLock) {
            reverbDry = NativeValidate.clampFinite(
                dry, 0f, 2f, NativeValidate.DEFAULT_REVERB_DRY,
            )
            reverbWetGain = NativeValidate.clampFinite(
                wetGain, 0f, NativeValidate.MAX_REVERB_WET_GAIN,
                NativeValidate.DEFAULT_REVERB_WET_GAIN,
            )
            tapRef.get()?.let { tap ->
                applyToTap(tap) { it.setReverbMix(reverbDry, reverbWetGain) }
            }
        }
    }

    /** 环绕：mode 0=关 1=声场 2=沉浸 3=旋转；amount/speedHz 的 NaN 回退默认 */
    fun setSurround(mode: Int, amount: Float, speedHz: Float) {
        synchronized(settingsLock) {
            surroundMode = mode.coerceIn(0, 3)
            surroundAmount = NativeValidate.clampFinite(
                amount, 0f, 1f, NativeValidate.DEFAULT_SURROUND_AMOUNT,
            )
            surroundSpeed = NativeValidate.clampFinite(
                speedHz, 0.02f, 0.6f, NativeValidate.DEFAULT_SURROUND_SPEED_HZ,
            )
            tapRef.get()?.let { tap ->
                applyToTap(tap) {
                    it.setSurround(surroundMode, surroundAmount, surroundSpeed)
                }
            }
        }
    }

    /**
     * UI 线程调用：取一帧频谱。
     * 抽头不可用或没有新数据时返回 0，调用方跳过这一帧即可。
     * 部分写入清零尾部；不可用/失败清零整帧，不留旧值冒充。
     */
    fun analyze(bins: FloatArray): Int {
        val current = tapRef.get()
        if (current == null || !current.isReady || analysisBroken.get()) {
            bins.fill(0f)
            return 0
        }
        return try {
            val written = current.analyze(bins)
            consecutiveAnalysisFailures.set(0)
            NativeAudioBridge.sanitizeBinCount(written, bins)
        } catch (e: LinkageError) {
            bins.fill(0f)
            onAnalysisFailure()
            0
        } catch (e: RuntimeException) {
            bins.fill(0f)
            onAnalysisFailure()
            0
        }
    }

    private fun onAnalysisFailure() {
        if (consecutiveAnalysisFailures.incrementAndGet() >= MAX_TRANSIENT_FEED_FAILURES) {
            analysisBroken.set(true)
        }
    }

    override fun onReset() {
        val old = synchronized(settingsLock) {
            waveformRef.getAndSet(null)?.let { closeWaveformPair(it) }
            tempoKeyRef.getAndSet(null)?.let { runIsolated { it.close() } }
            waveformDurationMs = 0L
            waveformAnchorMs = 0L
            tapRef.getAndSet(null)
        }
        closeQuietly(old)
        configuredChannels = 0
        configuredSampleRate = 0
        hrtfAvailable = false
        clearBrokenState()
    }

    /**
     * 上次 flush 后是否开过任何效果（settingsLock 内读写）。
     * 效果关掉后内核可能仍闩锁常驻（人声/修复/8D 等延迟线），
     * 第一次 flush 必须重建会话清掉，之后才可跳过。
     */
    private var effectLatch = false

    /** settingsLock 内调用：当前存储设置里有没有任一效果在开 */
    private fun anyEffectEnabledLocked(): Boolean =
        eqEnabled || vinylEnabled || surroundMode != 0 ||
            reverbPreset != 0 || irWav != null || hrtfRequested ||
            vocalMode != NativeVocal.MODE_ORIGINAL ||
            multibandEnabled || expanderEnabled || roomEqEnabled ||
            headphoneEnabled || crossfeedStrength > 0f ||
            orbit8dEnabled || declipEnabled || denoiseEnabled

    override fun onFlush() {
        // 注意：这里绝不能调 android.os.SystemClock 之类的东西。
        // 这个处理器有纯 JVM 单测（SpectrumAudioProcessorTest），
        // 在单元测试里 android.* 的实现是 "not mocked"，一调就抛。
        // seek/切歌：清效果尾巴，防止上一段串到下一段。
        // 但 tap.flush 是「重建 native 会话 + 重放全部设置 + 关旧
        // 会话」，在播放线程同步执行；默认全关时没有尾巴可清，
        // 跳过重建（频谱 ring 约一窗内被新样本覆盖，响度/假无损
        // 累积由播放器 resetAnalysis 单独清），默认路径零阻塞。
        val needFlush = synchronized(settingsLock) {
            val active = anyEffectEnabledLocked()
            val needed = active || effectLatch
            effectLatch = active
            needed
        }
        if (needFlush) {
            tapRef.get()?.let { current -> runIsolated { current.flush() } }
        }
        // flush 后首块从播放器给的锚点重新计数（seek/切歌位置）
        waveformAnchorPending.set(true)
        consecutiveFeedFailures.set(0)
    }

    /** setter 下发并隔离异常；返回值透传（false = 设置没下去，调用方据此判断） */
    private fun applyToTap(tap: SoundTap, block: (SoundTap) -> Boolean): Boolean {
        // 用户调任何效果 = 立即重试效果链，不等熔断冷却走完
        if (broken.get()) {
            broken.set(false)
            consecutiveFeedFailures.set(0)
        }
        return runIsolated { block(tap) } ?: false
    }

    /**
     * 隔离 LinkageError/RuntimeException；OOM 等 Error 不吞。
     * setter 失败**不熔断整条链**：旧实现任一 setter 撞 LinkageError
     * 就 fuseBroken，EQ/混响/频谱一起静默失效到下次 configure。
     */
    private inline fun <T> runIsolated(block: () -> T): T? =
        try {
            block()
        } catch (e: LinkageError) {
            null
        } catch (e: RuntimeException) {
            null
        }

    private fun fuseBroken() {
        broken.set(true)
        // 冷却约 2 秒音频后自动重试（queueInput 按帧扣减）
        brokenCooldownFrames.set(
            (configuredSampleRate.coerceAtLeast(8000) * 2).toLong(),
        )
    }

    private fun clearBrokenState() {
        broken.set(false)
        consecutiveFeedFailures.set(0)
        analysisBroken.set(false)
        consecutiveAnalysisFailures.set(0)
    }

    private fun closeQuietly(tap: SoundTap?) {
        if (tap == null) return
        try {
            tap.close()
        } catch (e: LinkageError) {
            // 关闭失败不连累播放：句柄守卫有兜底回收
        } catch (e: RuntimeException) {
            // 同上
        }
    }

    companion object {
        /** 增益的合法区间：0 会把整首歌变成静音，必须挡住 */
        const val MIN_GAIN = 0.1f
        const val MAX_GAIN = 4.0f

        /** feed 返回 false 的连续熔断阈值（抛异常则立即熔断） */
        internal const val MAX_TRANSIENT_FEED_FAILURES = 3

        private val SUPPORTED_ENCODINGS = setOf(
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_FLOAT,
            C.ENCODING_PCM_24BIT,
        )

        /** 非有限回退 1.0（不静音），有限钳到 [MIN_GAIN, MAX_GAIN] */
        internal fun sanitizeGain(value: Float): Float =
            NativeValidate.clampFinite(value, MIN_GAIN, MAX_GAIN, 1f)
    }
}

