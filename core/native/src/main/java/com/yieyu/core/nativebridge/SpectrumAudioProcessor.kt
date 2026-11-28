package com.yieyu.core.nativebridge

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.audio.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ExoPlayer 音频管线里的“抽头”：
 *
 *   MediaCodec 解码 -> AudioProcessingPipeline -> [SpectrumAudioProcessor] -> AudioTrack
 *                                                         |
 *                                                   C/C++ (FFT / 增益)
 *
 * 关键点：
 * 1. onConfigure 返回输入格式 => isActive() == true，sink 才会真的把数据喂进来；
 * 2. queueInput 原样拷到 output buffer 返回 true，音频数据不被破坏（纯旁路抽头）；
 * 3. 只从 ByteBuffer 读，不落盘、不碰文件。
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
            AudioFormat.NOT_SET // 其它编码直接旁路
        }

    override fun queueInput(inputBuffer: ByteBuffer): Boolean {
        val format = inputAudioFormat
        if (format.encoding != C.ENCODING_PCM_16BIT) return false

        val byteCount = inputBuffer.remaining()
        if (byteCount < 2) return false
        val sampleCount = byteCount / 2

        if (scratch.size < sampleCount) scratch = ShortArray(sampleCount)

        // 只读一份，不动 inputBuffer 的 position
        inputBuffer.duplicate()
            .order(ByteOrder.nativeOrder())
            .asShortBuffer()
            .get(scratch, 0, sampleCount)

        // 1) 音效：C 层就地增益 + 限幅
        if (gain != 1f) {
            NativeAudioBridge.applyGain(scratch, sampleCount, gain)
        }

        // 2) 可视化：C++ 层 FFT，限流到 ~20fps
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

        // 3) 原样写出（长度不变，管线不会错位）
        val output = replaceOutputBuffer(byteCount)
        output.asShortBuffer().put(scratch, 0, sampleCount)
        output.position(byteCount)
        output.flip()
        return true
    }

    override fun onFlush() {
        lastAnalysisMs = 0L
    }
}
