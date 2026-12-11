package com.yieyu.core.nativebridge

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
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
 * - feed 抛异常 = 致命，立即熔断；feed 返回 false = 瞬时（格式/缓冲问题），
 *   连续 [MAX_TRANSIENT_FEED_FAILURES] 次才熔断，成功即清零。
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
     * 最近一块输入 RMS（0..1，增益前）。响度均衡在 UI/主线程慢速读它，
     * 音频线程不参与。抽头不可用/没数据返回 0。
     */
    fun lastInputRms(): Float = tapRef.get()?.lastInputRms() ?: 0f

    private val tapRef = AtomicReference<SoundTap?>(null)

    /** 串行化 setter 存值+下发 与 configure 重放+发布；音频线程不参与 */
    private val settingsLock = Any()

    @Volatile
    private var configuredChannels: Int = 0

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

    /** 保险丝：抽头路径致命异常/连续失败后，退化为字节直传（configure 新 tap 重置） */
    private val broken = AtomicBoolean(false)
    private val consecutiveFeedFailures = AtomicInteger(0)

    /** 分析路径（analyze）单独熔断，不连累播放 */
    private val analysisBroken = AtomicBoolean(false)
    private val consecutiveAnalysisFailures = AtomicInteger(0)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val supported = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT &&
            inputAudioFormat.channelCount in 1..2 &&
            inputAudioFormat.sampleRate > 0
        if (!supported) {
            // 不支持格式：关掉旧 tap 并清状态，不能留着被 setter 误用/泄漏
            val old = synchronized(settingsLock) { tapRef.getAndSet(null) }
            closeQuietly(old)
            configuredChannels = 0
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
        }
        closeQuietly(old)

        clearBrokenState()
        return inputAudioFormat
    }

    /** 把存储的全部设置重放到新 tap，逐项隔离：一项抛异常不挡其它项、不穿出 configure */
    private fun replaySettings(tap: SoundTap) {
        applyToTap(tap) { it.setEq(eqEnabled, 31, eqGains) }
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
        if (!inputBuffer.hasRemaining()) {
            replaceOutputBuffer(0).flip()
            return
        }
        // Media3 PCM16 契约即小端；这里只声明字节序，不做转换
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        val byteCount = inputBuffer.remaining()

        val current = tapRef.get()
        val output = replaceOutputBuffer(byteCount).order(ByteOrder.LITTLE_ENDIAN)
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
                // 抽头是通过 JNI 直接写内存地址的，**不会推进 ByteBuffer 的 position**。
                // 少了下面这行，flip() 之后 limit 还是 0 → 输出空缓冲 → 播放器收到空数据 → 没声音。
                output.position(outputOffset + byteCount)
                output.flip()
                return
            }
            if (!threw) {
                // 返回 false 是瞬时失败（缓冲/格式问题）：连续多次才熔断，
                // 一次失败不许把 EQ/混响/频谱永久打死
                val failures = consecutiveFeedFailures.incrementAndGet()
                if (failures >= MAX_TRANSIENT_FEED_FAILURES) {
                    fuseBroken()
                }
            }
            // 输出可能被写了一半：把 position 拉回起点，下面字节直传整体覆盖
            output.position(outputOffset)
        }

        // 回退路径：纯 Kotlin 字节直传，不依赖任何 native 代码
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
        val old = synchronized(settingsLock) { tapRef.getAndSet(null) }
        closeQuietly(old)
        configuredChannels = 0
        hrtfAvailable = false
        clearBrokenState()
    }

    override fun onFlush() {
        // 注意：这里绝不能调 android.os.SystemClock 之类的东西。
        // 这个处理器有纯 JVM 单测（SpectrumAudioProcessorTest），
        // 在单元测试里 android.* 的实现是 "not mocked"，一调就抛。
        // seek/切歌：清 ring 与效果尾巴，防止上一段串到下一段
        tapRef.get()?.let { current -> runIsolated { current.flush() } }
        consecutiveFeedFailures.set(0)
    }

    /** setter 下发并隔离异常；返回值透传（false = 设置没下去，调用方据此判断） */
    private fun applyToTap(tap: SoundTap, block: (SoundTap) -> Boolean): Boolean =
        runIsolated { block(tap) } ?: false

    /** 隔离 LinkageError/RuntimeException；OOM 等 Error 不吞 */
    private inline fun <T> runIsolated(block: () -> T): T? =
        try {
            block()
        } catch (e: LinkageError) {
            fuseBroken()
            null
        } catch (e: RuntimeException) {
            null
        }

    private fun fuseBroken() {
        broken.set(true)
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

        /** 非有限回退 1.0（不静音），有限钳到 [MIN_GAIN, MAX_GAIN] */
        internal fun sanitizeGain(value: Float): Float =
            NativeValidate.clampFinite(value, MIN_GAIN, MAX_GAIN, 1f)
    }
}

