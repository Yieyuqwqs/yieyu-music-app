package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/**
 * 假无损鉴别器（C++ 内核 `dsp/lossless_probe.h`）。
 *
 * 干的事：一边听一边统计这首歌的高频到哪儿为止，判断"标称无损"是不是转码货。
 *
 * 线程约定（跟 C 侧一致，别混）：
 * - [feed] 可以在音频线程调：只做下混 + 入队，不做 FFT
 * - [drain] / [report] 只在界面/分析线程调
 *
 * 结论一律"大概率"：老录音高频本来就少，不能一口咬定。
 */
class NativeLosslessProbe(
    val sampleRate: Int,
    val channels: Int,
    fftSize: Int = DEFAULT_FFT,
) : Closeable {

    private var handle: Long = 0L

    val isReady: Boolean get() = handle != 0L

    init {
        if (NativeAudioBridge.isAvailable && sampleRate > 0 && channels > 0) {
            handle = nativeCreate(sampleRate, channels, fftSize)
        }
    }

    /** 音频线程路径：direct buffer（零拷贝） */
    fun feed(buffer: ByteBuffer, lengthBytes: Int) {
        if (handle == 0L || !buffer.isDirect || lengthBytes <= 0) return
        nativeFeedDirect(handle, buffer, lengthBytes)
    }

    /** 离线/测试路径：一次性拷进 native */
    fun feed(pcm: ShortArray, channelCount: Int = channels) {
        if (handle == 0L || pcm.isEmpty()) return
        nativeFeedShorts(handle, pcm, channelCount)
    }

    /** 分析线程：最多做 maxFrames 帧 FFT，返回实际帧数 */
    fun drain(maxFrames: Int = 32): Int =
        if (handle == 0L) 0 else nativeDrain(handle, maxFrames)

    /** 取当前统计；so 未加载或参数异常返回 null（不要当成"已有结论"） */
    fun report(): LosslessReport? {
        if (handle == 0L) return null
        val out = DoubleArray(SLOTS)
        if (nativeReport(handle, out) != SLOTS) return null
        return LosslessReport(
            cutoffHz = out[0],
            dropDb = out[1],
            confidence = out[2],
            verdict = out[3].toInt(),
            score = out[6].toInt(),
            hardEdge = out[7].toInt(),
            frames = out[4].toInt(),
            seconds = out[5],
        )
    }

    fun reset() {
        if (handle != 0L) nativeReset(handle)
    }

    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    private external fun nativeCreate(sampleRate: Int, channels: Int, fftSize: Int): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeReset(handle: Long)
    private external fun nativeFeedDirect(handle: Long, buffer: ByteBuffer, lengthBytes: Int)
    private external fun nativeFeedShorts(handle: Long, pcm: ShortArray, channels: Int)
    private external fun nativeDrain(handle: Long, maxFrames: Int): Int
    private external fun nativeReport(handle: Long, out: DoubleArray): Int

    companion object {
        /** 4096 点在 44.1k 下约 10.8Hz/bin：判 14.5k/16k/19.5k 这三道坎够用 */
        const val DEFAULT_FFT = 4096
        const val VERDICT_UNKNOWN = LosslessReport.VERDICT_UNKNOWN
        const val VERDICT_TRUE = LosslessReport.VERDICT_TRUE
        const val VERDICT_320 = LosslessReport.VERDICT_320
        const val VERDICT_MID = LosslessReport.VERDICT_MID
        const val VERDICT_LOW = LosslessReport.VERDICT_LOW
        const val VERDICT_SOFT = LosslessReport.VERDICT_SOFT
        private const val SLOTS = LosslessReport.SLOTS
    }
}
