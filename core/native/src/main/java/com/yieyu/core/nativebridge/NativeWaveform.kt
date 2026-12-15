package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/** 波形峰值（纯 C++ 内核 `dsp/waveform.h`）：流式播放渐进填充的真波形。 */
class NativeWaveform(
    val totalFrames: Long,
    val bucketCount: Int = DEFAULT_BUCKET_COUNT,
    val channels: Int,
) : Closeable {

    private val guard = NativeHandleGuard { handle -> nativeDestroy(handle) }

    val isReady: Boolean get() = guard.isReady

    /** 致命 JNI 错误（缺符号等），null = 正常 */
    val fatalError: String? get() = guard.fatalError

    init {
        guard.installIf(
            NativeAudioBridge.isUsable &&
            totalFrames > 0 &&
            bucketCount in 1..MAX_BUCKET_COUNT &&
            channels in 1..NativeValidate.MAX_CHANNELS,
        ) { nativeCreate(totalFrames, bucketCount, channels) }
        guard.registerForCleanup(this)
    }

    /** 喂一块交错 PCM16。[startFrame] 为第一帧的绝对帧位置，乱序/重叠/重复喂都安全（同桶取 max，
     * 覆盖率不重复计数），越界部分自动裁掉。 */
    fun feed(
        buffer: ByteBuffer,
        offsetBytes: Int,
        lengthBytes: Int,
        startFrame: Long,
    ): Int {
        return NativeValidate.validOffsetFeed(
            buffer, offsetBytes, lengthBytes, channels * 2,
        ).whenValid(0) {
            guard.withHandle {
                nativeFeed(it, buffer, offsetBytes, lengthBytes, startFrame, channels)
            } ?: 0
        }
    }

    /** 写出每桶峰值（0..1，未知桶为 [UNKNOWN_PEAK]）与每桶覆盖率（0..1，
     * 分辨率 1/16 桶）到调用方数组（容量须 >= [bucketCount]，可复用免分配）。 */
    fun snapshotInto(peaks: FloatArray, bucketCoverage: FloatArray): Float =
        (peaks.size >= bucketCount && bucketCoverage.size >= bucketCount)
            .whenValid(-1f) {
                guard.withHandle { nativeSnapshot(it, peaks, bucketCoverage) } ?: -1f
            }

    /** 一次性快照（分配新数组，UI 低频调用够用）；不可用返回 null */
    fun snapshot(): WaveformSnapshot? {
        val peaks = FloatArray(bucketCount)
        val bucketCoverage = FloatArray(bucketCount)
        val coverage = snapshotInto(peaks, bucketCoverage)
        return coverage.takeIf { it >= 0f }
            ?.let { WaveformSnapshot(peaks, bucketCoverage, it) }
    }

    /** 清空已测数据（切歌若复用同一实例时调；通常直接重建） */
    fun reset(): Boolean = guard.withHandle { nativeReset(it) } != null

    override fun close() {
        guard.close()
    }

    private external fun nativeCreate(totalFrames: Long, bucketCount: Int, channels: Int): Long
    private external fun nativeReset(handle: Long)
    private external fun nativeFeed(
        handle: Long,
        buffer: ByteBuffer,
        offsetBytes: Int,
        lengthBytes: Int,
        startFrame: Long,
        channels: Int,
    ): Int
    private external fun nativeSnapshot(
        handle: Long,
        peaks: FloatArray,
        bucketCoverage: FloatArray,
    ): Float

    companion object {
        init { NativeBindTable.ensure() }
        const val DEFAULT_BUCKET_COUNT = 240
        const val MAX_BUCKET_COUNT = 8192

        /** 未测过区域的峰值标记：未知，不是静音 */
        const val UNKNOWN_PEAK = -1f

        /** 用时长（ms）+ 采样率建：totalFrames = durationMs * sampleRate / 1000 */
        fun fromDuration(
            durationMs: Long,
            sampleRate: Int,
            bucketCount: Int = DEFAULT_BUCKET_COUNT,
            channels: Int,
        ): NativeWaveform = NativeWaveform(
            totalFrames = (durationMs > 0 && sampleRate > 0).whenValid(0L) {
                durationMs * sampleRate / 1000
            },
            bucketCount = bucketCount,
            channels = channels,
        )

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}

/** 波形快照：[peaks] 中 -1 = 未知（未播放到），0 = 测过的真静音 */
class WaveformSnapshot(
    val peaks: FloatArray,
    val bucketCoverage: FloatArray,
    val coverage: Float,
)
