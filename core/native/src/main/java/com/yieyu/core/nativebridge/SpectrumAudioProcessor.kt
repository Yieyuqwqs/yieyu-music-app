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
 * 要点（Media3 1.4 语义）：
 * 1. onConfigure 返回输入格式 => isActive() = true，sink 才会喂数据；
 * 2. queueInput 返回 Unit，实现必须自己推进 inputBuffer.position 表示"已消费"；
 * 3. 原样写出等长数据，音频不被破坏。
 */
class SpectrumAudioProcessor(
    private val binCount: Int = NativeAudioBridge.BIN_COUNT,
    private val analysisIntervalMs: Long = 50L,
    private val onSpectrum: (FloatArray) -> Unit,
) : BaseAudioProcessor() {

    /** 音效：主增益（1.0 = 不处理） */
    @Volatile
    var gain: Float = 1f

    private var scratch = ShortArray(0)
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
        val format = inputAudioFormat
        val byteCount = inputBuffer.remaining()

        if (byteCount < 2 || format.encoding != C.ENCODING_PCM_16BIT) {
            // 非 PCM16：原样透传，但仍要消费输入
            val passthrough = replaceOutputBuffer(byteCount)
            passthrough.put(inputBuffer)
            passthrough.flip()
            return
        }

        val sampleCount = byteCount / 2
        if (scratch.size < sampleCount) scratch = ShortArray(sampleCount)

        // 只读一份样本，不动 inputBuffer 的读写指针
        inputBuffer.duplicate()
            .order(ByteOrder.nativeOrder())
            .asShortBuffer()
            .get(scratch, 0, sampleCount)

        // 声明输入已被消费（Media3 要求实现方推进 position）
        inputBuffer.position(inputBuffer.limit())

        // 音效：C 层就地增益。
        // 放大时走软限幅（避免削成方波），衰减时线性即可。
        if (gain > 1f) {
            NativeAudioBridge.applyGainSoft(scratch, sampleCount, gain)
        } else if (gain < 1f) {
            NativeAudioBridge.applyGain(scratch, sampleCount, gain)
        }

        // 可视化：C++ FFT，限流 ~20fps
        val now = SystemClock.elapsedRealtime()
        if (now - lastAnalysisMs >= analysisIntervalMs) {
            lastAnalysisMs = now
            val written = NativeAudioBridge.spectrum(
                pcm = scratch,
                length = sampleCount,
                channels = format.channelCount,
                outBins = bins,
            )
            if (written > 0) onSpectrum(bins.copyOf(written))
        }

        // 原样写出（长度不变，管线不会错位）
        val output = replaceOutputBuffer(byteCount)
        output.asShortBuffer().put(scratch, 0, sampleCount)
        output.position(byteCount)
        output.flip()
    }

    override fun onFlush() {
        lastAnalysisMs = 0L
    }
}
