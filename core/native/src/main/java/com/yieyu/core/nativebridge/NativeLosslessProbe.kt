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
 * 句柄由 [NativeHandleGuard] 守卫：close 与 feed/drain 真互斥，
 * 忘 close 时有兜底回收。
 *
 * 缓冲区契约：direct + 小端；从 position 起喂 [lengthBytes] 字节，
 * 必须是整帧且不超过 remaining，否则忽略不进 JNI。
 *
 * 结论一律"大概率"：老录音高频本来就少，不能一口咬定。
 */
class NativeLosslessProbe(
    val sampleRate: Int,
    val channels: Int,
    fftSize: Int = DEFAULT_FFT,
) : Closeable {

    private val guard = NativeHandleGuard { handle -> nativeDestroy(handle) }

    val isReady: Boolean get() = guard.isReady

    /** 致命 JNI 错误（缺符号等），null = 正常 */
    val fatalError: String? get() = guard.fatalError

    init {
        if (NativeAudioBridge.isUsable &&
            NativeValidate.validRateChannels(sampleRate, channels) &&
            validFftSize(fftSize)
        ) {
            try {
                guard.install(nativeCreate(sampleRate, channels, fftSize))
            } catch (e: LinkageError) {
                guard.markFatal(e)
            }
        }
        guard.registerForCleanup(this)
    }

    /** 音频线程路径：direct buffer（零拷贝）。@return true = 已喂入 */
    fun feed(buffer: ByteBuffer, lengthBytes: Int): Boolean {
        val frameBytes = channels * 2
        if (lengthBytes <= 0 || frameBytes <= 0 || lengthBytes % frameBytes != 0) return false
        if (!NativeValidate.isUsableBuffer(buffer, writable = false)) return false
        if (lengthBytes > buffer.remaining()) return false
        val window = NativeValidate.windowBuffer(buffer, lengthBytes)
        return guard.withHandle { nativeFeedDirect(it, window, lengthBytes) } != null
    }

    /** 离线/测试路径：一次性拷进 native。channelCount 必须整除样本数 */
    fun feed(pcm: ShortArray, channelCount: Int = channels): Boolean {
        if (pcm.isEmpty() || channelCount !in 1..NativeValidate.MAX_CHANNELS) return false
        if (pcm.size % channelCount != 0) return false
        return guard.withHandle { nativeFeedShorts(it, pcm, channelCount) } != null
    }

    /**
     * 分析线程：最多做 maxFrames 帧 FFT，返回实际帧数。
     * maxFrames<=0 返回 0 且不进 JNI（旧 native 会把 <=0 改成做 1 帧，违文档）。
     */
    fun drain(maxFrames: Int = 32): Int {
        if (maxFrames <= 0) return 0
        val drained = guard.withHandle { nativeDrain(it, maxFrames) } ?: 0
        return drained.coerceIn(0, maxFrames)
    }

    /** 取当前统计；so 未加载或参数异常返回 null（不要当成"已有结论"） */
    fun report(): LosslessReport? {
        val out = DoubleArray(SLOTS)
        val written = guard.withHandle { nativeReport(it, out) } ?: return null
        if (written != SLOTS) return null
        return LosslessReport.fromSlots(out)
    }

    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    override fun close() {
        guard.close()
    }

    private external fun nativeCreate(sampleRate: Int, channels: Int, fftSize: Int): Long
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

        /** FFT 点数必须是 512..16384 的 2 的幂 */
        internal fun validFftSize(fftSize: Int): Boolean =
            fftSize in 512..16_384 && (fftSize and (fftSize - 1)) == 0

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
