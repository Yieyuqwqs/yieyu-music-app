package com.yieyu.core.nativebridge

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
 * - analyze/poll 异常单独熔断分析路径，不连累播放；configure 新 tap 全部重置。
 * - 熔断状态同步写 [AudioRuntimeStats.broken]，自检不再假绿。
 * - 调试日志异步派发：音频线程只往无锁环里写原始值，拼字符串与
 *   debugSink（可能写 SAF）都在后台线程，绝不堵音频回调。
 */
class SpectrumAudioProcessor(
    private val onDebug: (String) -> Unit = { message -> debugSink?.invoke(message) },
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

    private val calls = AtomicInteger(0)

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

    /** 分析路径（analyze/poll）单独熔断，不连累播放 */
    private val analysisBroken = AtomicBoolean(false)
    private val consecutiveAnalysisFailures = AtomicInteger(0)

    /** 复用的耗时槽位，音频线程每 64 块采样时零分配 */
    private val timingBuffer = FloatArray(6)

    /** 本处理器的 queueInput 调试环（实例级，避免多处理器串日志） */
    private val debugRing = DebugRing()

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
            AudioRuntimeStats.configured = false
            AudioRuntimeStats.tapReady = false
            AudioRuntimeStats.sampleRate = 0
            AudioRuntimeStats.channels = 0
            AudioRuntimeStats.lastConfigureLine =
                "enc=${inputAudioFormat.encoding} ch=${inputAudioFormat.channelCount} unsupported"
            debug(
                "configure enc=${inputAudioFormat.encoding} " +
                    "ch=${inputAudioFormat.channelCount} → 旁路",
            )
            return AudioProcessor.AudioFormat.NOT_SET
        }

        val newTap = try {
            tapFactory(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        } catch (e: LinkageError) {
            recordError("tap 创建失败: ${e.message}")
            null
        } catch (e: RuntimeException) {
            recordError("tap 创建失败: ${e.message}")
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

        val ready = newTap?.isReady == true
        // 只有 tap 真就绪才记成功：创建失败不许 sessionsCreated++/configured=true 误报
        if (ready) AudioRuntimeStats.sessionsCreated.incrementAndGet()
        clearBrokenState()
        calls.set(0)
        AudioRuntimeStats.configured = ready
        AudioRuntimeStats.sampleRate = inputAudioFormat.sampleRate
        AudioRuntimeStats.channels = inputAudioFormat.channelCount
        AudioRuntimeStats.tapReady = ready
        AudioRuntimeStats.lastConfigureLine =
            "rate=${inputAudioFormat.sampleRate} ch=${inputAudioFormat.channelCount} tap=$ready"
        debug(
            "configure rate=${inputAudioFormat.sampleRate} " +
                "ch=${inputAudioFormat.channelCount} tap=$ready eq=$eqEnabled",
        )
        return inputAudioFormat
    }

    /** 把存储的全部设置重放到新 tap，逐项隔离：一项抛异常不挡其它项、不穿出 configure */
    private fun replaySettings(tap: SoundTap) {
        applyToTap(tap, "setEq") { it.setEq(eqEnabled, 31, eqGains) }
        applyToTap(tap, "setVinyl") {
            it.setVinyl(vinylEnabled, vinylAmount, vinylTube, vinylNoise, vinylWow)
        }
        applyToTap(tap, "setSurround") { it.setSurround(surroundMode, surroundAmount, surroundSpeed) }
        // 换歌重建会话后，IR 要重新装一次（否则混响默默退回算法内核）；失败是正常回退，不计数
        irWav?.let { wav -> runIsolated("loadIr") { tap.loadIr(wav) } }
        applyToTap(tap, "setReverb") { it.setReverb(reverbPreset, reverbWet) }
        applyToTap(tap, "setReverbMix") { it.setReverbMix(reverbDry, reverbWetGain) }
        // HRTF 同样要重放：旧实现漏了这步，换歌后假开着（available=true 实际已关）
        if (hrtfRequested) {
            val ok = runIsolated("setHrtf") { tap.setHrtf(true) } ?: false
            hrtfAvailable = ok
            if (ok) {
                hrtfListener?.let { listener ->
                    applyToTap(tap, "setHrtfListener") { it.setHrtfListener(listener) }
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

        // 计数：只要 queueInput 被调到，就证明抽头真的接进了播放链路。
        val queueCalls = AudioRuntimeStats.queueCalls.incrementAndGet()
        AudioRuntimeStats.bytesTotal.addAndGet(byteCount.toLong())
        AudioRuntimeStats.lastBlockBytes = byteCount

        val current = tapRef.get()
        if (queueCalls % 64L == 0L && current != null && !broken.get()) {
            // 零分配采样：复用 timingBuffer，不再每 64 块 new Timing
            val sampled = try {
                current.timingInto(timingBuffer)
            } catch (e: LinkageError) {
                false
            } catch (e: RuntimeException) {
                false
            }
            if (sampled) {
                AudioRuntimeStats.blocksSampled = timingBuffer[0].toLong()
                AudioRuntimeStats.lastNs = timingBuffer[1].toLong()
                AudioRuntimeStats.avgNs = timingBuffer[2].toLong()
                AudioRuntimeStats.maxNs = timingBuffer[3].toLong()
                AudioRuntimeStats.overBudget = timingBuffer[4].toInt()
                AudioRuntimeStats.budgetNs = timingBuffer[5].toLong()
            }
        }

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
                fuseBroken("tap.feed 链接错误: ${e.message}")
                false
            } catch (e: RuntimeException) {
                threw = true
                fuseBroken("tap.feed 异常: ${e.message}")
                false
            }
            if (ok) {
                consecutiveFeedFailures.set(0)
                inputBuffer.position(inputBuffer.limit())
                // 抽头是通过 JNI 直接写内存地址的，**不会推进 ByteBuffer 的 position**。
                // 少了下面这行，flip() 之后 limit 还是 0 → 输出空缓冲 → 播放器收到空数据 → 没声音。
                output.position(outputOffset + byteCount)
                output.flip()
                recordQueueDebug(byteCount, viaTap = true)
                return
            }
            if (!threw) {
                // 返回 false 是瞬时失败（缓冲/格式问题）：连续多次才熔断，
                // 一次失败不许把 EQ/混响/频谱永久打死
                val failures = consecutiveFeedFailures.incrementAndGet()
                if (failures >= MAX_TRANSIENT_FEED_FAILURES) {
                    fuseBroken("tap.feed 连续失败 $failures 次")
                }
            }
            // 输出可能被写了一半：把 position 拉回起点，下面字节直传整体覆盖
            output.position(outputOffset)
        }

        // 回退路径：纯 Kotlin 字节直传，不依赖任何 native 代码
        output.put(inputBuffer)
        output.flip()
        recordQueueDebug(byteCount, viaTap = false)
    }

    /** 音频线程只写原始值进环，不拼字符串、不调 sink */
    private fun recordQueueDebug(byteCount: Int, viaTap: Boolean) {
        if (calls.incrementAndGet() <= DEBUG_CALLS) {
            debugRing.record(byteCount, viaTap)
        }
    }

    /** 非音频线程把环里事件拼成日志异步发出 */
    private fun drainDebugRing() {
        debugRing.drain { message -> debug(message) }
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
                applyToTap(tap, "setVinyl") {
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
            if (tap != null) runIsolated("setHrtf") { tap.setHrtf(false) }
            return false
        }
        if (tap == null) {
            hrtfAvailable = false
            return false
        }
        val ok = runIsolated("setHrtf") { tap.setHrtf(true) } ?: false
        hrtfAvailable = ok
        if (ok) {
            hrtfListener?.let { listener ->
                applyToTap(tap, "setHrtfListener") { it.setHrtfListener(listener) }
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
                    applyToTap(tap, "setHrtfListener") { it.setHrtfListener(copy) }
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
                applyToTap(tap, "setEq") { it.setEq(enabled, 31, eqGains) }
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
                if (tap != null) runIsolated("loadIr") { tap.loadIr(wav) }
            }
            if (tap != null) {
                applyToTap(tap, "setReverb") { it.setReverb(reverbPreset, reverbWet) }
            }
            // 混响量推子就是「效果音量」：0~100% 映射到 0~240%，原声音量单独保留
            reverbWetGain = reverbWet * 2.4f
            if (tap != null) {
                applyToTap(tap, "setReverbMix") { it.setReverbMix(reverbDry, reverbWetGain) }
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
                applyToTap(tap, "setReverbMix") { it.setReverbMix(reverbDry, reverbWetGain) }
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
                applyToTap(tap, "setSurround") {
                    it.setSurround(surroundMode, surroundAmount, surroundSpeed)
                }
            }
        }
    }

    /**
     * UI 线程调用：取一次假无损统计。
     *
     * 内部会补做最多 16 帧 FFT（约 1.5 秒音频），所以别在音频线程调。
     * 返回 null = 这条路不可用（抽头没建起来 / so 没加载），界面必须如实显示"不可用"。
     * 连续抛异常会熔断分析路径，不再每帧重复抛。
     */
    fun pollLossless(): LosslessReport? {
        val current = tapRef.get() ?: return null
        if (!current.isReady || analysisBroken.get()) return null
        return try {
            val report = current.pollLossless()
            consecutiveAnalysisFailures.set(0)
            report
        } catch (e: LinkageError) {
            onAnalysisFailure("pollLossless 链接错误: ${e.message}")
            null
        } catch (e: RuntimeException) {
            onAnalysisFailure("pollLossless 异常: ${e.message}")
            null
        }
    }

    /** 切歌时清空统计；抽头没建好就什么都不用做 */
    fun resetLossless() {
        val current = tapRef.get() ?: return
        runIsolated("resetLossless") { current.resetLossless() }
    }

    /**
     * UI 线程调用：取一帧频谱。
     * 抽头不可用或没有新数据时返回 0，调用方跳过这一帧即可。
     * 部分写入清零尾部；不可用/失败清零整帧，不留旧值冒充。
     */
    fun analyze(bins: FloatArray): Int {
        drainDebugRing()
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
            onAnalysisFailure("analyze 链接错误: ${e.message}")
            0
        } catch (e: RuntimeException) {
            bins.fill(0f)
            onAnalysisFailure("analyze 异常: ${e.message}")
            0
        }
    }

    private fun onAnalysisFailure(message: String) {
        val failures = consecutiveAnalysisFailures.incrementAndGet()
        recordError(message)
        if (failures >= MAX_TRANSIENT_FEED_FAILURES) {
            analysisBroken.set(true)
            debug("分析路径熔断（连续失败 $failures 次）: $message")
        }
    }

    override fun onReset() {
        val old = synchronized(settingsLock) { tapRef.getAndSet(null) }
        closeQuietly(old)
        configuredChannels = 0
        calls.set(0)
        hrtfAvailable = false
        clearBrokenState()
        AudioRuntimeStats.configured = false
        AudioRuntimeStats.tapReady = false
        AudioRuntimeStats.sampleRate = 0
        AudioRuntimeStats.channels = 0
        drainDebugRing()
    }

    override fun onFlush() {
        // 注意：这里绝不能调 android.os.SystemClock 之类的东西。
        // 这个处理器有纯 JVM 单测（SpectrumAudioProcessorTest），
        // 在单元测试里 android.* 的实现是 "not mocked"，一调就抛。
        // seek/切歌：清 ring 与效果尾巴，防止上一段串到下一段
        val current = tapRef.get()
        if (current != null) {
            val flushed = runIsolated("flush") { current.flush() }
            if (flushed == false) recordError("tap.flush 不支持/失败，状态可能残留")
            runIsolated("resetLossless") { current.resetLossless() }
        }
        consecutiveFeedFailures.set(0)
        drainDebugRing()
        debug("flush")
    }

    /** setter 下发并隔离异常；tap 就绪却返回 false 时计数记录（设置没下去要有据） */
    private fun applyToTap(tap: SoundTap, name: String, block: (SoundTap) -> Boolean): Boolean {
        val ok = runIsolated(name) { block(tap) } ?: return false
        if (!ok && tap.isReady) {
            AudioRuntimeStats.setterFailures.incrementAndGet()
            recordError("$name 被抽头拒绝")
        }
        return ok
    }

    /** 隔离 LinkageError/RuntimeException；OOM 等 Error 不吞 */
    private inline fun <T> runIsolated(name: String, block: () -> T): T? =
        try {
            block()
        } catch (e: LinkageError) {
            fuseBroken("$name 链接错误: ${e.message}")
            null
        } catch (e: RuntimeException) {
            recordError("$name 异常: ${e.message}")
            null
        }

    private fun fuseBroken(reason: String) {
        if (broken.compareAndSet(false, true)) {
            AudioRuntimeStats.markBroken(reason)
            debug("抽头熔断，回退字节直传: $reason")
        } else {
            AudioRuntimeStats.lastError = reason
        }
    }

    private fun clearBrokenState() {
        broken.set(false)
        consecutiveFeedFailures.set(0)
        analysisBroken.set(false)
        consecutiveAnalysisFailures.set(0)
        AudioRuntimeStats.clearBroken()
    }

    private fun recordError(message: String) {
        AudioRuntimeStats.lastError = message
        debug(message)
    }

    private fun closeQuietly(tap: SoundTap?) {
        if (tap == null) return
        try {
            tap.close()
        } catch (e: LinkageError) {
            recordError("tap.close 链接错误: ${e.message}")
        } catch (e: RuntimeException) {
            recordError("tap.close 异常: ${e.message}")
        }
    }

    /** 异步派发：调用方线程（含音频线程）永不直接执行 onDebug/debugSink */
    private fun debug(message: String) {
        AsyncDebugLog.offer(onDebug, message)
    }

    companion object {
        /** 增益的合法区间：0 会把整首歌变成静音，必须挡住 */
        const val MIN_GAIN = 0.1f
        const val MAX_GAIN = 4.0f

        /** feed 返回 false 的连续熔断阈值（抛异常则立即熔断） */
        internal const val MAX_TRANSIENT_FEED_FAILURES = 3

        private const val DEBUG_CALLS = 6

        /** 非有限回退 1.0（不静音），有限钳到 [MIN_GAIN, MAX_GAIN] */
        internal fun sanitizeGain(value: Float): Float =
            NativeValidate.clampFinite(value, MIN_GAIN, MAX_GAIN, 1f)

        /**
         * 诊断出口（App 启动时挂上，写到用户选定的 SAF 目录）。
         * 静态入口而不是构造参数：播放线程会频繁创建处理器，
         * 让它直接依赖"写文件"会把层次搞乱。
         * 回调在后台日志线程执行，写文件不会堵音频回调。
         */
        @Volatile
        var debugSink: ((String) -> Unit)? = null
    }
}

/**
 * 调试日志异步派发：有界队列 + 单守护线程，offer 永不阻塞，
 * 队列满直接丢弃（调试日志不值得堵播放）。onDebug/debugSink 只在这里执行。
 */
private object AsyncDebugLog {

    private val queue = ArrayBlockingQueue<Pair<(String) -> Unit, String>>(128)

    @Volatile
    private var started = false

    fun offer(callback: (String) -> Unit, message: String) {
        ensureStarted()
        queue.offer(callback to message)
    }

    private fun ensureStarted() {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            Thread({
                while (true) {
                    val (callback, message) = try {
                        queue.take()
                    } catch (e: InterruptedException) {
                        continue
                    }
                    try {
                        callback(message)
                    } catch (e: Exception) {
                        // 日志回调抛异常不能杀死派发线程
                    } catch (e: LinkageError) {
                        // 同上
                    }
                }
            }, "yieyu-debug-log").apply { isDaemon = true }.start()
        }
    }
}

/**
 * queueInput 调试事件的无锁环：音频线程只写一个 Long（byteCount<<1 | viaTap），
 * 非音频线程 drain 时才拼字符串。环满覆盖最旧事件（调试信息可丢）。
 */
private class DebugRing {

    private companion object {
        const val CAPACITY = 64
    }
    private val slots = LongArray(CAPACITY)
    private val writeIndex = AtomicLong(0L)
    private var readIndex = 0L
    private val drainLock = Any()

    fun record(byteCount: Int, viaTap: Boolean) {
        val index = writeIndex.getAndIncrement()
        slots[(index % CAPACITY).toInt()] =
            (byteCount.toLong() shl 1) or (if (viaTap) 1L else 0L)
    }

    fun drain(emit: (String) -> Unit) {
        synchronized(drainLock) {
            val write = writeIndex.get()
            if (readIndex < write - CAPACITY) readIndex = write - CAPACITY
            while (readIndex < write) {
                val value = slots[(readIndex % CAPACITY).toInt()]
                readIndex++
                emit("queue in=${value shr 1}B viaTap=${value and 1L == 1L}")
            }
        }
    }
}
