package com.yieyu.core.player.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer

/**
 * 输出格式探针：挂在自定义处理器链尾（升频之后、静音跳过/Sonic 之前），
 * configure 时记录真正送往 AudioSink 的采样率/位深/声道，样本逐字节直通。
 *
 * 为什么要实测而不是读源文件标签：解码器输出格式、升频、DoP 载波
 * 都会改变最终格式，界面显示的必须是「送出去的是什么」。
 * Sonic/声码器在探针之后，但倍速中性时不改格式；直通模式下它们被
 * 强制中性（见 YieyuAudioProcessorChain.setBypass），探针口径成立。
 * 非直通且倍速非 1 时显示的是变速前格式——界面文案只在直通语境
 * 引用它，不冒充全时真值。
 */
class OutputFormatProbe(
    private val onFormat: (OutputFormat?) -> Unit,
) : BaseAudioProcessor() {

    @Volatile
    var current: OutputFormat? = null
        private set

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat,
    ): AudioProcessor.AudioFormat {
        val format = OutputFormat(
            sampleRate = inputAudioFormat.sampleRate,
            bitDepth = when (inputAudioFormat.encoding) {
                C.ENCODING_PCM_16BIT -> 16
                C.ENCODING_PCM_24BIT -> 24
                C.ENCODING_PCM_32BIT -> 32
                C.ENCODING_PCM_FLOAT -> -32
                C.ENCODING_PCM_8BIT -> 8
                else -> 0
            },
            channelCount = inputAudioFormat.channelCount,
        )
        if (format != current) {
            current = format
            onFormat(format)
        }
        // NOT_SET = 本处理器不改变格式（BaseAudioProcessor 语义：原样透传）
        return AudioProcessor.AudioFormat.NOT_SET
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val out = replaceOutputBuffer(inputBuffer.remaining())
        out.put(inputBuffer)
        out.flip()
    }

    override fun onReset() {
        if (current != null) {
            current = null
            onFormat(null)
        }
    }
}
