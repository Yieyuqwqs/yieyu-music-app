package com.yieyu.core.nativebridge

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder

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
 */
class SpectrumAudioProcessor(
    private val onDebug: (String) -> Unit = { message -> debugSink?.invoke(message) },
    /**
     * 抽头工厂。默认 null 表示"按需创建 C 侧会话"。
     * 单测里注入假实现，就能在纯 JVM 上验证"不碰样本"这条硬保证。
     */
    private val tapFactory: (sampleRate: Int, channels: Int) -> SoundTap? = { rate, channels ->
        if (NativeAudioBridge.isAvailable) NativeSoundTap(rate, channels) else null
    },
) : BaseAudioProcessor() {

    /** 主增益（只在 applyGain 打开时生效） */
    @Volatile
    var gain: Float = 1f

    /** 当前这块是否允许改样本。默认 false：频谱只"看"不改。 */
    @Volatile
    var allowSampleModification: Boolean = false

    private var tap: SoundTap? = null
    private var calls = 0

    /** 31 段 EQ 设置（UI 线程写，音频线程读） */
    @Volatile
    /** 味精（黑胶/胆机）当前设置，建会话后要补发一次 */
    private var vinylEnabled: Boolean = false
    private var vinylAmount: Float = 0.35f
    private var vinylTube: Boolean = true
    private var vinylNoise: Boolean = true
    private var vinylWow: Boolean = true

    private var reverbPreset: Int = 0
    private var reverbWet: Float = 0.35f
    /** 原声音量（0~1）与效果音量上限（0~2.4），对应老项目的双推子 */
    private var reverbDry: Float = 1.0f
    private var reverbWetGain: Float = 0.84f

    /**
     * 已装载的 IR。必须在对象里留住：
     * 换歌会重建会话，重建后要重新装一次，否则混响会悄悄退回算法内核。
     */
    private var irWav: ByteArray? = null

    private var surroundMode: Int = 0

    private var surroundAmount: Float = 0.35f
    private var surroundSpeed: Float = 0.12f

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

    @Volatile
    private var eqGains: FloatArray = FloatArray(31)



    /** 保险丝：抽头路径出过任何异常后，永久退化为字节直传 */
    @Volatile
    private var broken = false

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val supported = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT &&
            inputAudioFormat.channelCount in 1..2
        if (!supported) {
            onDebug("configure enc=${inputAudioFormat.encoding} ch=${inputAudioFormat.channelCount} → 旁路")
            return AudioProcessor.AudioFormat.NOT_SET
        }
        // 采样率/声道变了就重建会话（会话是按格式绑定的）
        runCatching { tap?.close() }
        tap = runCatching { tapFactory(inputAudioFormat.sampleRate, inputAudioFormat.channelCount) }
            .getOrNull()
        // 抽头刚建好，把当前 EQ / 味精设置补发下去（否则要等用户再拖一次滑块才生效）
        tap?.setEq(eqEnabled, 31, eqGains)
        tap?.setVinyl(vinylEnabled, vinylAmount, vinylTube, vinylNoise, vinylWow)
        tap?.setSurround(surroundMode, surroundAmount, surroundSpeed)
        // 换歌重建会话后，IR 要重新装一次（否则混响默默退回算法内核）
        irWav?.let { tap?.loadIr(it) }
        tap?.setReverb(reverbPreset, reverbWet)
        tap?.setReverbMix(reverbDry, reverbWetGain)

        // 记下"真实链路配置成功"——自检报告靠这个区分"模块能跑"与"链路在跑"

        AudioRuntimeStats.sessionsCreated.incrementAndGet()
        AudioRuntimeStats.configured = true

        AudioRuntimeStats.sampleRate = inputAudioFormat.sampleRate
        AudioRuntimeStats.channels = inputAudioFormat.channelCount
        AudioRuntimeStats.tapReady = tap?.isReady == true
        AudioRuntimeStats.lastConfigureLine = "rate=${inputAudioFormat.sampleRate} ch=${inputAudioFormat.channelCount} tap=${tap?.isReady == true}"

        onDebug(
            "configure rate=${inputAudioFormat.sampleRate} ch=${inputAudioFormat.channelCount} " +
                "tap=${tap?.isReady == true} eq=$eqEnabled",
        )
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) {
            replaceOutputBuffer(0).flip()
            return
        }
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        val byteCount = inputBuffer.remaining()

        // 计数：只要 queueInput 被调到，就证明抽头真的接进了播放链路。
        // 这是区分"模块能跑"和"链路在跑"的唯一证据。
        // 注意：这里**不要**用 `calls` 这个名字——本函数里另有一个调试计数器 `calls`，
        // 用同名 val 会把它的 `calls++` 变成"给 val 赋值"，直接编译不过（CI #402 就是这样红的）。
        val queueCalls = AudioRuntimeStats.queueCalls.incrementAndGet()
        AudioRuntimeStats.bytesTotal.addAndGet(byteCount.toLong())
        AudioRuntimeStats.lastBlockBytes = byteCount
        if (queueCalls % 64L == 0L) {

            tap?.timing()?.let { t ->
                AudioRuntimeStats.blocksSampled = t.blocks
                AudioRuntimeStats.lastNs = t.lastNs
                AudioRuntimeStats.avgNs = t.avgNs
                AudioRuntimeStats.maxNs = t.maxNs
                AudioRuntimeStats.overBudget = t.overBudget
                AudioRuntimeStats.budgetNs = t.budgetNs
            }
        }

        val output = replaceOutputBuffer(byteCount).order(ByteOrder.LITTLE_ENDIAN)

        val current = tap
        if (!broken && current != null && current.isReady) {
            val outputOffset = output.position()
            val ok = runCatching {
                current.feed(
                    input = inputBuffer,
                    inputOffset = inputBuffer.position(),
                    lengthBytes = byteCount,
                    output = output,
                    outputOffset = outputOffset,
                    gain = gain,
                    applyGain = allowSampleModification,
                )
            }.getOrElse {
                onDebug("tap.feed 异常：${it.message}")
                AudioRuntimeStats.lastError = it.message ?: "未知"

                false
            }
            if (ok) {
                inputBuffer.position(inputBuffer.limit())
                // 抽头是通过 JNI 直接写内存地址的，**不会推进 ByteBuffer 的 position**。
                // 少了下面这行，flip() 之后 limit 还是 0 → 输出空缓冲 → 播放器收到空数据 → 没声音。
                // （这条是纯 JVM 单测用假抽头抓出来的：假抽头也照 JNI 的方式只写内存）
                output.position(outputOffset + byteCount)
                output.flip()
                if (calls <= DEBUG_CALLS) onDebug("queue in=${byteCount}B viaTap=true")
                calls++
                return
            }
            broken = true
            onDebug("抽头回退到字节直传（broken=true）")
        }

        // 回退路径：纯 Kotlin 字节直传，不依赖任何 native 代码
        output.put(inputBuffer)
        output.flip()
        if (calls <= DEBUG_CALLS) onDebug("queue in=${byteCount}B viaTap=false")
        calls++
    }

    /**
     * 设置 31 段 EQ。关闭时 C 侧逐字节透传，打开后 EQ 在音频链路上生效。
     * gainsDb 长度不足 31 的部分按 0dB 处理。
     */
    fun setVinyl(enabled: Boolean, amount: Float, tube: Boolean, noise: Boolean, wow: Boolean) {
        vinylEnabled = enabled
        vinylAmount = amount.coerceIn(0f, 1f)
        vinylTube = tube
        vinylNoise = noise
        vinylWow = wow
        tap?.setVinyl(vinylEnabled, vinylAmount, vinylTube, vinylNoise, vinylWow)
    }

    /**
     * 头追空间音频开关。
     * @return true = 真的可用（SDK 已链上并初始化成功）；false = 这轮不可用，
     *         UI 要如实显示"不可用"，不要假装打开了。
     */
    fun setHrtf(enabled: Boolean): Boolean {
        hrtfRequested = enabled
        if (!enabled) {
            hrtfAvailable = false
            tap?.setHrtf(false)
            return false
        }
        val ok = tap?.setHrtf(true) == true
        hrtfAvailable = ok
        if (ok) hrtfListener?.let { tap?.setHrtfListener(it) }
        return ok
    }

    /**
     * 头部朝向（传感器线程调用，频率可达 50~100Hz）。
     * 这里只做一次数组拷贝 + 一次 JNI 调用，不分配其它对象；不可用时直接丢弃。
     */
    fun setHrtfListener(values: FloatArray) {
        if (!hrtfRequested) return
        val copy = values.copyOf(9)
        hrtfListener = copy
        if (hrtfAvailable) tap?.setHrtfListener(copy)
    }

    fun setEq(enabled: Boolean, gainsDb: FloatArray) {

        eqEnabled = enabled
        eqGains = if (gainsDb.size >= 31) gainsDb.copyOf(31) else gainsDb.copyOf(31)
        tap?.setEq(enabled, 31, eqGains)
    }

    /**
     * 环绕：mode 0=关 1=声场 2=沉浸 3=旋转。
     * 换歌会重建会话，所以值要存下来、configure 时重放（与 EQ 同样处理）。
     */
    /**
     * 混响：preset 0=关；irWav 非空时先装 IR。
     * 装 IR 失败不影响出声——回退算法混响，界面上的说明会写明哪种在跑。
     */
    fun setReverb(preset: Int, wet: Float, wav: ByteArray? = null) {
        reverbPreset = preset.coerceIn(0, 13)
        reverbWet = wet.coerceIn(0f, 1f)
        if (wav != null) {
            irWav = wav
            tap?.loadIr(wav)
        }
        tap?.setReverb(reverbPreset, reverbWet)
        // 混响量推子就是「效果音量」：0~100% 映射到 0~240%，原声音量单独保留
        reverbWetGain = reverbWet * 2.4f
        tap?.setReverbMix(reverbDry, reverbWetGain)
    }

    /**
     * 干/湿双音量（老项目「原声音量 / 效果音量」）。
     * 拖动时要立刻听到变化，所以直接下发；没有 tap 时只记下来，等 configure 再补。
     */
    fun setReverbMix(dry: Float, wetGain: Float) {
        reverbDry = dry.coerceIn(0f, 2f)
        reverbWetGain = wetGain.coerceIn(0f, 3f)
        tap?.setReverbMix(reverbDry, reverbWetGain)
    }

    fun setSurround(mode: Int, amount: Float, speedHz: Float) {

        surroundMode = mode.coerceIn(0, 3)
        surroundAmount = amount.coerceIn(0f, 1f)
        surroundSpeed = speedHz.coerceIn(0.02f, 0.6f)
        tap?.setSurround(surroundMode, surroundAmount, surroundSpeed)
    }


    /**
     * UI 线程调用：取一次假无损统计。
     *
     * 内部会补做最多 16 帧 FFT（约 1.5 秒音频），所以别在音频线程调。
     * 返回 null = 这条路不可用（抽头没建起来 / so 没加载），界面必须如实显示"不可用"。
     */
    fun pollLossless(): LosslessReport? {
        val current = tap ?: return null
        if (!current.isReady) return null
        return runCatching { current.pollLossless() }.getOrNull()
    }

    /** 切歌时清空统计；抽头没建好就什么都不用做 */
    fun resetLossless() {
        runCatching { tap?.resetLossless() }
    }

    /**
     * UI 线程调用：取一帧频谱。
     * 抽头不可用或没有新数据时返回 0，调用方跳过这一帧即可。
     */
    fun analyze(bins: FloatArray): Int {
        val current = tap ?: return 0
        if (!current.isReady) return 0
        return runCatching { current.analyze(bins) }.getOrDefault(0)
    }

    override fun onReset() {
        runCatching { tap?.close() }
        tap = null
        calls = 0
        broken = false
    }

    override fun onFlush() {
        // 注意：这里绝不能调 android.os.SystemClock 之类的东西。
        // 这个处理器有纯 JVM 单测（SpectrumAudioProcessorTest），
        // 在单元测试里 android.* 的实现是 "not mocked"，一调就抛，8 个测试会全挂。
        onDebug("flush")
    }

    companion object {
        /** 增益的合法区间：0 会把整首歌变成静音，必须挡住 */
        const val MIN_GAIN = 0.1f
        const val MAX_GAIN = 4.0f

        private const val DEBUG_CALLS = 6

        /**
         * 诊断出口（App 启动时挂上，写到用户选定的 SAF 目录）。
         * 静态入口而不是构造参数：播放线程会频繁创建处理器，
         * 让它直接依赖"写文件"会把层次搞乱。
         */
        @Volatile
        var debugSink: ((String) -> Unit)? = null
    }
}
