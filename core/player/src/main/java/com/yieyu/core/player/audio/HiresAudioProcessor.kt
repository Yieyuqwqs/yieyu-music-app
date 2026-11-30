package com.yieyu.core.player.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import com.yieyu.core.nativebridge.NativeHires
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 升频（Hi-Res）音频处理器：把 PCM16 从源采样率重采样到更高输出率。
 *
 * 为什么自己做：系统的 AudioTrack 只做廉价线性插值，把 44.1k 标成 192k
 * 只是改标签，高频反而更容易镜像折叠。内核实现在 `dsp/hires.h`：
 * 多相 Blackman 窗 sinc（48 抽头 / 相位），每相位归一化到 DC=1。
 *
 * 行为约定：
 * - 关（targetRate = 0）或目标不高于源 → 逐字节直通，一个样本都不动；
 * - 开了 → configure 返回新的 AudioFormat，sink 会按新采样率打开；
 * - 换歌/seek 会重建会话，处理器内部会重置历史，不会把上一首的尾巴带进来。
 */
class HiresAudioProcessor : BaseAudioProcessor() {

    /** 目标输出率；0 = 关闭。改这个值要在下一次 configure 才生效 */
    @Volatile
    var targetRate: Int = 0

    /** 最近一次是否真的升频（UI 与自检用） */
    @Volatile
    var active: Boolean = false
        private set

    /** 最近一次的诊断：[就绪, 相位数, 输入率, 输出率] */
    @Volatile
    var lastDebug: IntArray? = null
        private set

    private var resampler: NativeHires? = null
    private var inDirect: ByteBuffer? = null
    private var outDirect: ByteBuffer? = null

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        releaseResampler()
        active = false
        lastDebug = null
        val target = targetRate
        if (target <= inputAudioFormat.sampleRate) return AudioProcessor.AudioFormat.NOT_SET
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioProcessor.AudioFormat.NOT_SET
        if (inputAudioFormat.channelCount !in 1..2) return AudioProcessor.AudioFormat.NOT_SET

        val core = NativeHires(inputAudioFormat.sampleRate, inputAudioFormat.channelCount, target)
        if (!core.isReady) {
            core.close()
            return AudioProcessor.AudioFormat.NOT_SET
        }
        resampler = core
        active = true
        lastDebug = core.debug()
        return AudioProcessor.AudioFormat(core.outputRate, inputAudioFormat.channelCount, C.ENCODING_PCM_16BIT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        val core = resampler
        if (!active || core == null) {
            // 直通：逐字节复制，绝不吃声音
            val size = inputBuffer.remaining()
            val out = replaceOutputBuffer(size)
            out.put(inputBuffer)
            out.flip()
            return
        }
        val channels = inputAudioFormat.channelCount
        val frameBytes = 2 * channels
        val byteCount = inputBuffer.remaining()
        val frames = byteCount / frameBytes
        if (frames <= 0) {
            replaceOutputBuffer(0).flip()
            return
        }

        val src = ensureIn(byteCount)
        src.clear()
        val limit = inputBuffer.limit()
        inputBuffer.limit(inputBuffer.position() + frames * frameBytes)
        src.put(inputBuffer)
        inputBuffer.limit(limit)
        src.flip()

        val maxFrames = core.maxFrames(frames)
        val dst = ensureOut(maxFrames * frameBytes)
        dst.clear()
        val produced = core.process(src, frames, dst, maxFrames)
        val outBytes = produced * frameBytes
        val out = replaceOutputBuffer(outBytes)
        dst.position(0)
        dst.limit(outBytes)
        out.put(dst)
        out.flip()
    }

    override fun onFlush() {
        resampler?.reset()
    }

    override fun onReset() {
        releaseResampler()
        active = false
    }

    private fun releaseResampler() {
        resampler?.close()
        resampler = null
        inDirect = null
        outDirect = null
    }

    private fun ensureIn(bytes: Int): ByteBuffer {
        val current = inDirect
        if (current != null && current.capacity() >= bytes) return current
        val fresh = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN)
        inDirect = fresh
        return fresh
    }

    private fun ensureOut(bytes: Int): ByteBuffer {
        val current = outDirect
        if (current != null && current.capacity() >= bytes) return current
        val fresh = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN)
        outDirect = fresh
        return fresh
    }
}
