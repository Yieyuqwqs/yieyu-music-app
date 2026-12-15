package com.yieyu.core.nativebridge

import java.nio.ByteBuffer

/** 假无损检测的 JNI 外壳（四层证据算法，内核在 `dsp/lossless.h`）。 */
class NativeLossless(
    val sampleRate: Int,
) : AutoCloseable {

    private val guard = NativeHandleGuard { handle -> nativeDestroy(handle) }

    val isReady: Boolean get() = guard.isReady

    /** 致命 JNI 错误（缺符号等），null = 正常 */
    val fatalError: String? get() = guard.fatalError

    init {
        guard.installIf(
            NativeAudioBridge.isUsable &&
            sampleRate in 8_000..384_000,
        ) { nativeCreate(sampleRate) }
        guard.registerForCleanup(this)
    }

    /** 音频线程：喂交错 PCM16，只累积不判决（预分配、零锁）。 */
    fun feed(input: ByteBuffer, frames: Int, channels: Int): Int {
        val bytes = frames.toLong() * channels * 2L
        return (frames > 0 && channels in 1..2 &&
            NativeValidate.isUsableBuffer(input, writable = false) &&
            bytes <= input.remaining())
            .whenValid(0) {
                val window = NativeValidate.windowBuffer(input, bytes.toInt())
                val consumed = guard.withHandle { handle ->
                    nativeFeed(handle, window, frames, channels)
                } ?: 0
                consumed.takeIf { it in 0..frames } ?: 0
            }
    }

    /** 清空累积（切歌/seek 时调）；下一块 feed 开头生效，在此之前 report 为未知 */
    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /** 非音频线程：取当前判决。未就绪/样本不足时 verdict=[Verdict.UNKNOWN] */
    fun report(): Report {
        val values = FloatArray(5)
        guard.withHandle { nativeReport(it, values) } ?: return Report.UNKNOWN
        return Report(
            cutoffHz = values[0],
            dropDb = values[1],
            confidence = values[2].toInt().coerceIn(0, 100),
            verdict = Verdict.fromCode(values[3].toInt()),
            analyzedSeconds = values[4],
        )
    }

    override fun close() {
        guard.close()
    }

    enum class Verdict(val code: Int, val label: String) {
        UNKNOWN(0, "还判不了"),
        LIKELY_LOSSLESS(1, "大概率真无损"),
        SUSPECT_320K(2, "疑似 320k 转码"),
        SUSPECT_MID_LOW(3, "疑似中低码率转码"),
        NATURAL_DECAY(4, "高频自然衰减，判不了"),
        ;

        companion object {
            fun fromCode(code: Int): Verdict =
                entries.firstOrNull { it.code == code } ?: UNKNOWN
        }
    }

    data class Report(
        /** 边缘估计 Hz；未知时为 0，不要展示 */
        val cutoffHz: Float,
        /** 平台到顶端三带中位数的跌落 dB；未知时为 0 */
        val dropDb: Float,
        /** 0..100，对结论的确定度（不是音质分） */
        val confidence: Int,
        val verdict: Verdict,
        /** 已累积时长；未知时 UI 据此显示「分析中 Xs」 */
        val analyzedSeconds: Float,
    ) {
        val label: String get() = verdict.label

        /** 歌曲信息里的一行摘要，如「大概率真无损 · 截止 20.2kHz · 置信 100」 */
        val summary: String
            get() = when (verdict) {
                Verdict.UNKNOWN -> "还判不了 · 已分析 ${analyzedSeconds.toInt()}s"
                else -> "$label · 截止 ${"%.1f".format(cutoffHz / 1000f)}kHz · 置信 $confidence"
            }

        companion object {
            val UNKNOWN = Report(0f, 0f, 0, Verdict.UNKNOWN, 0f)
        }
    }

    private external fun nativeCreate(sampleRate: Int): Long
    private external fun nativeReset(handle: Long)
    private external fun nativeFeed(
        handle: Long,
        input: ByteBuffer,
        frames: Int,
        channels: Int,
    ): Int

    private external fun nativeReport(handle: Long, out: FloatArray): Int

    companion object {
        init { NativeBindTable.ensure() }
        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
