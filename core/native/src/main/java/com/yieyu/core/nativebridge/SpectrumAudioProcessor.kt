package com.yieyu.core.nativebridge

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ExoPlayer 音频管线里的抽头：
 *
 *   MediaCodec -> AudioProcessingPipeline -> [SpectrumAudioProcessor] -> AudioTrack
 *                                                    |
 *                                              C/C++ FFT / 增益
 *
 * ## 为什么重写过一版
 *
 * 上一版用 `inputBuffer.duplicate().asShortBuffer()` 读、`output.asShortBuffer().put()` 写。
 * 读没问题，**写有问题**：`asShortBuffer()` 的字节序继承宿主 ByteBuffer，
 * 而宿主是 Media3 复用缓冲，它的 order 不由我们决定。一旦 order 与数据实际字节序不一致，
 * 写出去的就是字节被交换过的样本——轻则变成刺耳噪声，重则整段被当成静音。
 * 这类问题在真机上表现为"进度在走、没有声音"，非常难查。
 *
 * 这一版的原则：**不猜字节序**。统一按小端解释（PCM16 在 Media3 里就是小端），
 * 读进来的原始字节最后原样写回，字节序不参与任何决策。
 *
 * 注意：这个抽头目前默认**不启用**（见 ExoMusicPlayer.AUDIO_TAP_ENABLED）。
 */
class SpectrumAudioProcessor(
    private val binCount: Int = NativeAudioBridge.BIN_COUNT,
    private val analysisIntervalMs: Long = 50L,
    private val onSpectrum: (FloatArray) -> Unit,
    /**
     * 时间源。抽出来是为了能在纯 JVM 单测里跑——
     * android.os.SystemClock 在单元测试里没有实现，直接调会抛异常。
     */
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    /** C 侧增益（可注入：单测里没有 .so，直接调 JNI 会 UnsatisfiedLinkError） */
    private val gainApplier: (ShortArray, Int, Float) -> Unit = { pcm, length, value ->
        NativeAudioBridge.applyGain(pcm, length, value)
    },
    /** C 侧软限幅增益 */
    private val gainSoftApplier: (ShortArray, Int, Float) -> Unit = { pcm, length, value ->
        NativeAudioBridge.applyGainSoft(pcm, length, value)
    },
    /** C++ FFT：写入 outBins，返回写入的柱子数 */
    private val spectrumAnalyzer: (ShortArray, Int, Int, FloatArray) -> Int = { pcm, length, channels, outBins ->
        NativeAudioBridge.spectrum(pcm = pcm, length = length, channels = channels, outBins = outBins)
    },
    /**
     * 是否允许**改动样本**（即应用增益）。
     *
     * 默认 false：频谱只"看"不改。这条是硬约束——频谱是锦上添花，
     * 只要它有可能动到音频数据，就有把声音改没的能力（增益为 0 就是纯静音）。
     * 增益是独立功能，需要时由调用方显式打开。
     */
    private val allowSampleModification: Boolean = false,
    /** 诊断出口：默认写到 companion 里挂的 sink（App 会把它接到 SAF 日志文件） */
    private val onDebug: (String) -> Unit = { message -> debugSink?.invoke(message) },
) : BaseAudioProcessor() {

    /** 音效：主增益（1.0 = 不处理） */
    @Volatile
    var gain: Float = 1f

    private var samples = ShortArray(0)
    private var bytes = ByteArray(0)
    private val bins = FloatArray(binCount)
    private var lastAnalysisMs = 0L

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val supported = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT &&
            inputAudioFormat.channelCount in 1..2
        onDebug(
            "configure rate=${inputAudioFormat.sampleRate} ch=${inputAudioFormat.channelCount} " +
                "enc=${inputAudioFormat.encoding} supported=$supported " +
                "modify=$allowSampleModification gain=$gain",
        )
        return if (supported) inputAudioFormat else AudioProcessor.AudioFormat.NOT_SET
    }

    /**
     * 保险丝：一旦抽头内部出现任何异常，从此以后只做纯透传。
     *
     * 宁可没有频谱，也不能因为可视化代码把声音搞没——这是上一次"有进度没声音"教出来的规矩。
     */
    @Volatile
    private var broken = false

    /** 只用来限流诊断输出：前几块详细记，之后不再刷日志 */
    private var calls = 0

    override fun queueInput(inputBuffer: ByteBuffer) {
        val byteCount = inputBuffer.remaining()
        val format = inputAudioFormat

        if (broken) {
            val passthrough = replaceOutputBuffer(byteCount.coerceAtLeast(0))
            passthrough.put(inputBuffer)
            passthrough.flip()
            return
        }
        try {
            process(inputBuffer, byteCount, format)
        } catch (t: Throwable) {
            broken = true
            // 异常可能发生在已消费部分输入之后：这里不再尝试补救，
            // 直接把剩余内容透传出去，保证这一块不丢数据。
            val remaining = inputBuffer.remaining()
            val passthrough = replaceOutputBuffer(remaining.coerceAtLeast(0))
            passthrough.put(inputBuffer)
            passthrough.flip()
        }
    }

    private fun process(inputBuffer: ByteBuffer, byteCount: Int, format: AudioFormat) {

        if (byteCount < 2 || format.encoding != C.ENCODING_PCM_16BIT) {
            // 非 PCM16 或空缓冲：原样透传（put 会把输入 position 推到 limit，等于声明已消费）
            val passthrough = replaceOutputBuffer(byteCount.coerceAtLeast(0))
            passthrough.put(inputBuffer)
            passthrough.flip()
            return
        }

        // 显式声明字节序：参考实现里两处都这么做。虽然我们按字节整体搬运、
        // 结果不受 order 影响，但少一个不确定变量就少一处可能出错的地方。
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        if (bytes.size < byteCount) bytes = ByteArray(byteCount)
        if (samples.size < byteCount / 2) samples = ShortArray(byteCount / 2)

        // 一次性把输入字节读出来并消费：后面只碰我们自己这两块缓冲
        inputBuffer.get(bytes, 0, byteCount)

        val sampleCount = byteCount / 2
        // 固定按小端解释（PCM16 in Media3 就是小端），不看宿主 buffer 的 order
        ByteBuffer.wrap(bytes, 0, byteCount)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
            .get(samples, 0, sampleCount)

        // 音效：只有显式允许改样本时才动数据。
        // gain 在这里再 clamp 一次——持久化恢复出来的值可能是 0（历史脏数据），
        // 0 增益等于把整首歌乘成静音，而播放状态看起来完全正常，极难排查。
        val effectiveGain = gain.coerceIn(MIN_GAIN, MAX_GAIN)
        if (allowSampleModification && effectiveGain > 1.01f) {
            gainSoftApplier(samples, sampleCount, effectiveGain)
            writeSamples(samples, sampleCount)
        } else if (allowSampleModification && effectiveGain < 0.99f) {
            gainApplier(samples, sampleCount, effectiveGain)
            writeSamples(samples, sampleCount)
        }

        // 可视化：C++ FFT，限流 ~20fps
        val now = clock()
        if (now - lastAnalysisMs >= analysisIntervalMs) {
            lastAnalysisMs = now
            val written = spectrumAnalyzer(samples, sampleCount, format.channelCount, bins)
            if (written > 0) onSpectrum(bins.copyOf(written))
        }

        // 原样写出（字节数不变，管线不会错位）
        val output = replaceOutputBuffer(byteCount).order(ByteOrder.LITTLE_ENDIAN)
        output.put(bytes, 0, byteCount)
        output.flip()
        if (calls <= DEBUG_CALLS) {
            onDebug("queue in=${byteCount}B samples=$sampleCount out=${byteCount}B gain=$gain")
        }
        calls++
    }

    /** 增益改过样本后写回同一份字节缓冲（仍然小端） */
    private fun writeSamples(source: ShortArray, count: Int) {
        ByteBuffer.wrap(bytes, 0, count * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
            .put(source, 0, count)
    }

    override fun onFlush() {
        lastAnalysisMs = 0L
        onDebug("flush")
    }

    companion object {
        /** 增益的合法区间：0 会把整首歌变成静音，必须挡住 */
        const val MIN_GAIN = 0.1f
        const val MAX_GAIN = 4.0f

        private const val DEBUG_CALLS = 5

        /**
         * 诊断出口（App 启动时挂上，写到用户选定的 SAF 目录）。
         *
         * 用静态入口而不是往构造参数里塞回调：ExoMusicPlayer 在播放线程里被频繁创建，
         * 让它去依赖"写文件"这种事会把层次搞乱；这里只留一个可空钩子，默认什么都不做。
         */
        @Volatile
        var debugSink: ((String) -> Unit)? = null
    }
}
