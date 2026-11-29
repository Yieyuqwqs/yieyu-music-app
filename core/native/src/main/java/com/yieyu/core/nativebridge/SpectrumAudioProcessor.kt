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
) : BaseAudioProcessor() {

    /** 音效：主增益（1.0 = 不处理） */
    @Volatile
    var gain: Float = 1f

    private var samples = ShortArray(0)
    private var bytes = ByteArray(0)
    private val bins = FloatArray(binCount)
    private var lastAnalysisMs = 0L

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat =
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT &&
            inputAudioFormat.channelCount in 1..2
        ) {
            inputAudioFormat // 激活自己，格式不变
        } else {
            AudioProcessor.AudioFormat.NOT_SET // 其它编码旁路
        }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val byteCount = inputBuffer.remaining()
        val format = inputAudioFormat

        if (byteCount < 2 || format.encoding != C.ENCODING_PCM_16BIT) {
            // 非 PCM16 或空缓冲：原样透传（put 会把输入 position 推到 limit，等于声明已消费）
            val passthrough = replaceOutputBuffer(byteCount.coerceAtLeast(0))
            passthrough.put(inputBuffer)
            passthrough.flip()
            return
        }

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

        // 音效：C 层就地增益。放大走软限幅（避免削成方波），衰减线性即可
        if (gain > 1f) {
            NativeAudioBridge.applyGainSoft(samples, sampleCount, gain)
            writeSamples(samples, sampleCount)
        } else if (gain < 1f) {
            NativeAudioBridge.applyGain(samples, sampleCount, gain)
            writeSamples(samples, sampleCount)
        }

        // 可视化：C++ FFT，限流 ~20fps
        val now = SystemClock.elapsedRealtime()
        if (now - lastAnalysisMs >= analysisIntervalMs) {
            lastAnalysisMs = now
            val written = NativeAudioBridge.spectrum(
                pcm = samples,
                length = sampleCount,
                channels = format.channelCount,
                outBins = bins,
            )
            if (written > 0) onSpectrum(bins.copyOf(written))
        }

        // 原样写出（字节数不变，管线不会错位）
        val output = replaceOutputBuffer(byteCount)
        output.put(bytes, 0, byteCount)
        output.flip()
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
    }
}
