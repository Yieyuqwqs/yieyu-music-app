package com.yieyu.core.player.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import com.yieyu.core.nativebridge.NativeHires
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 升频（Hi-Res）音频处理器：把 PCM16 从源采样率重采样到更高输出率。为什么自己做：
 * 系统的 AudioTrack 只做廉价线性插值，把 44.1k 标成 192k 只是改标签，高频反而更容易镜像折叠。 */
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

    /** 非整帧的尾字节：留到下一块头部拼齐，绝不能丢（丢一个声道样本后续左右互换） */
    private var leftover = ByteArray(0)
    private var endOfStreamQueued = false

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        releaseResampler()
        active = false
        lastDebug = null
        leftover = ByteArray(0)
        endOfStreamQueued = false
        val target = targetRate.takeIf {
            it in setOf(96_000, 192_000) &&
                it > inputAudioFormat.sampleRate &&
                inputAudioFormat.encoding == C.ENCODING_PCM_16BIT &&
                inputAudioFormat.channelCount in 1..2
        } ?: return AudioProcessor.AudioFormat.NOT_SET

        val core = NativeHires(inputAudioFormat.sampleRate, inputAudioFormat.channelCount, target)
        core.takeIf { it.isReady } ?: run {
            core.close()
            return AudioProcessor.AudioFormat.NOT_SET
        }
        resampler = core
        active = true
        lastDebug = core.debug()
        return AudioProcessor.AudioFormat(core.outputRate, inputAudioFormat.channelCount, C.ENCODING_PCM_16BIT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val core = resampler
        core?.takeIf { active } ?: run {
            // 直通：逐字节复制，绝不吃声音
            val size = inputBuffer.remaining()
            val out = replaceOutputBuffer(size)
            out.put(inputBuffer)
            out.flip()
            return
        }
        val channels = inputAudioFormat.channelCount
        val frameBytes = 2 * channels
        // 拼上上一块的尾字节，再切整帧；尾巴留给下一块。inputBuffer 必须消费到 limit。
        val incoming = ByteArray(inputBuffer.remaining())
        inputBuffer.get(incoming)
        val joined = leftover.joinLeftover(incoming)
        val frames = joined.size / frameBytes
        leftover = joined.copyOfRange(frames * frameBytes, joined.size)
        frames.takeIf { it > 0 } ?: run {
            replaceOutputBuffer(0).flip()
            return
        }
        val producedBytes = produceBytes(core, joined, frames, frameBytes)
        val out = replaceOutputBuffer(producedBytes.size)
        out.put(producedBytes)
        out.flip()
    }

    /** 重采样一帧块，返回产出字节（不直接写 outputBuffer，EOS 排空要累积） */
    private fun produceBytes(core: NativeHires, bytes: ByteArray, frames: Int, frameBytes: Int): ByteArray {
        val src = ensureIn(frames * frameBytes)
        src.clear()
        src.put(bytes, 0, frames * frameBytes)
        src.flip()
        val maxFrames = core.maxFrames(frames).coerceAtLeast(0)
        maxFrames.takeIf { it > 0 } ?: return ByteArray(0)
        val dst = ensureOut(maxFrames * frameBytes)
        dst.clear()
        // native 返回值不可信时钳制，负数/超容量不能把播放打崩
        val produced = core.process(src, frames, dst, maxFrames).coerceIn(0, maxFrames)
        val out = ByteArray(produced * frameBytes)
        dst.position(0)
        dst.limit(out.size)
        dst.get(out)
        return out
    }

    // BaseAudioProcessor.queueEndOfStream() 是 final，排空钩子是 onQueueEndOfStream
    override fun onQueueEndOfStream() {
        val core = resampler
        core?.takeIf { active && !endOfStreamQueued }?.let { core ->
            endOfStreamQueued = true
            // 排空滤波历史：喂静音帧把曲尾推出去，否则每首歌尾巴被截一小段。
            // 尾字节不足一帧的部分补零成整帧一并送入。产出累积后一次写入。
            val channels = inputAudioFormat.channelCount
            val frameBytes = 2 * channels
            val chunks = mutableListOf<ByteArray>()
            leftover.takeIf { it.isNotEmpty() }?.let { tail ->
                val padded = ByteArray(frameBytes)
                tail.copyInto(padded)
                leftover = ByteArray(0)
                chunks += produceBytes(core, padded, 1, frameBytes)
            }
            val silence = ByteArray(1024 * frameBytes)
            var guard = 0
            // 产出为空或明显少于一整块静音的等效输出，说明历史已排空
            var chunkSize = Int.MAX_VALUE
            while (guard++ < 8 && chunkSize >= 512 * frameBytes) {
                val chunk = produceBytes(core, silence, 1024, frameBytes)
                chunk.takeIf { it.isNotEmpty() }?.let { chunks += it }
                chunkSize = chunk.size
            }
            val total = chunks.sumOf { it.size }
            val out = replaceOutputBuffer(total)
            chunks.forEach { out.put(it) }
            out.flip()
        }
    }

    override fun onFlush() {
        leftover = ByteArray(0)
        endOfStreamQueued = false
        resampler?.reset()
    }

    override fun onReset() {
        releaseResampler()
        active = false
    }

    private fun releaseResampler() {
        leftover = ByteArray(0)
        endOfStreamQueued = false
        resampler?.close()
        resampler = null
        inDirect = null
        outDirect = null
    }

    private fun ensureIn(bytes: Int): ByteBuffer =
        inDirect?.takeIf { it.capacity() >= bytes }
            ?: ByteBuffer.allocateDirect(bytes)
                .order(ByteOrder.LITTLE_ENDIAN)
                .also { inDirect = it }

    private fun ensureOut(bytes: Int): ByteBuffer =
        outDirect?.takeIf { it.capacity() >= bytes }
            ?: ByteBuffer.allocateDirect(bytes)
                .order(ByteOrder.LITTLE_ENDIAN)
                .also { outDirect = it }
}
