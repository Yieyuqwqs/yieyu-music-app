package com.yieyu.core.player.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import com.yieyu.core.domain.model.DualEarLogic
import com.yieyu.core.domain.model.EarSide
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 双耳双歌的声道处理器：把一首歌下混为单声道，只送目标耳，
 * 另一侧恒静音。两台播放器各挂一个（左/右），合起来就是
 * 左耳一首、右耳一首。
 *
 * 只收 PCM16 1–2 声道（sink 已关 float 输出，解码器给的就是它）；
 * 其它格式返回 NOT_SET 旁路——旁路意味着两耳都听得到这首，
 * 所以 [active] 如实暴露，界面/日志能查，不假装隔离成功。
 * 混音数学在 domain [DualEarLogic]，可单测。
 */
class EarChannelProcessor(private val side: EarSide) : BaseAudioProcessor() {

    /** 最近一次 configure 是否真的在做声道隔离 */
    @Volatile
    var active: Boolean = false
        private set

    /** 非整帧尾字节：留到下一块拼齐，丢了会左右错位 */
    private var leftover = ByteArray(0)

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat,
    ): AudioProcessor.AudioFormat {
        leftover = ByteArray(0)
        active = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT &&
            inputAudioFormat.channelCount in 1..2
        if (!active) return AudioProcessor.AudioFormat.NOT_SET
        // 输出恒立体声：目标耳有声、另一侧静音
        return AudioProcessor.AudioFormat(
            inputAudioFormat.sampleRate,
            2,
            C.ENCODING_PCM_16BIT,
        )
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!active) {
            val out = replaceOutputBuffer(inputBuffer.remaining())
            out.put(inputBuffer)
            out.flip()
            return
        }
        val channels = inputAudioFormat.channelCount
        val frameBytes = 2 * channels
        val incoming = ByteArray(inputBuffer.remaining())
        inputBuffer.get(incoming)
        val joined = if (leftover.isEmpty()) incoming else leftover + incoming
        val frames = joined.size / frameBytes
        leftover = joined.copyOfRange(frames * frameBytes, joined.size)
        val out = replaceOutputBuffer(frames * 4)
        out.order(ByteOrder.LITTLE_ENDIAN)
        var offset = 0
        repeat(frames) {
            val frame = if (channels == 2) {
                DualEarLogic.mixFrameToEar(
                    left = readShortLe(joined, offset),
                    right = readShortLe(joined, offset + 2),
                    side = side,
                )
            } else {
                DualEarLogic.mixMonoFrameToEar(readShortLe(joined, offset), side)
            }
            out.putShort(frame[0].toShort())
            out.putShort(frame[1].toShort())
            offset += frameBytes
        }
        out.flip()
    }

    override fun onFlush() {
        leftover = ByteArray(0)
    }

    override fun onReset() {
        leftover = ByteArray(0)
        active = false
    }

    private fun readShortLe(bytes: ByteArray, offset: Int): Short =
        ((bytes[offset].toInt() and 0xFF) or
            (bytes[offset + 1].toInt() shl 8)).toShort()
}
