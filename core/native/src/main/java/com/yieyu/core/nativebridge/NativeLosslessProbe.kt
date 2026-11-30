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

    /** 一次统计结果。字段含义与 C 侧 [yieyu::LosslessReport] 一一对应。 */
    data class Report(
        /** 高频截止点（Hz）；0 = 判不出来 */
        val cutoffHz: Double,
        /** 截止点以上的残余电平（dB，相对 1~4kHz）；越小说明切得越干净 */
        val levelDb: Double,
        /** 0..1：数据量与墙壁干净程度的乘积 */
        val confidence: Double,
        val verdict: Int,
        /** 已累计的 FFT 帧数 */
        val frames: Int,
        /** 已统计秒数 */
        val seconds: Double,
    ) {
        /** 有没有得出档位（帧数不够时是 false，界面必须如实说"还在攒"） */
        val isConclusive: Boolean get() = verdict != VERDICT_UNKNOWN

        /** 给人看的一句话结论；永远带"大概率"三个字 */
        val label: String
            get() = when (verdict) {
                VERDICT_TRUE -> "大概率真无损（截止 ${fmt(cutoffHz)}）"
                VERDICT_320 -> "大概率 320k 转码（截止 ${fmt(cutoffHz)}）"
                VERDICT_MID -> "大概率 192~256k（截止 ${fmt(cutoffHz)}）"
                VERDICT_LOW -> "大概率 128k 或更低（截止 ${fmt(cutoffHz)}）"
                else -> "还判不了（已统计 ${"%.1f".format(seconds)} 秒）"
            }

        private fun fmt(hz: Double): String =
            if (hz >= 1000.0) "%.1fk".format(hz / 1000.0) else "%.0fHz".format(hz)
    }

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
    fun report(): Report? {
        if (handle == 0L) return null
        val out = DoubleArray(SLOTS)
        if (nativeReport(handle, out) != SLOTS) return null
        return Report(
            cutoffHz = out[0],
            levelDb = out[1],
            confidence = out[2],
            verdict = out[3].toInt(),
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
        const val VERDICT_UNKNOWN = 0
        const val VERDICT_TRUE = 1
        const val VERDICT_320 = 2
        const val VERDICT_MID = 3
        const val VERDICT_LOW = 4
        private const val SLOTS = 6
    }
}
