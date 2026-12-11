package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/**
 * 波形峰值（纯 C++ 内核 `dsp/waveform.h`）：流式播放渐进填充的真波形。
 *
 * 与"按时长伪造一条波形"的区别：每桶只有测过才有峰值，没播放到的区域
 * 峰值是 [UNKNOWN_PEAK]（-1），UI 应画占位（低透明度平线/骨架），
 * 测到哪画到哪；seek 到后面再播回来，中间区域会自己补上。
 *
 * 数据通路与 [NativeEq31] 一致：DirectByteBuffer 直达 C ABI，样本不经过
 * Kotlin 数组；feed 零分配零锁，可在音频线程调用，snapshot 可在 UI 线程
 * 并发调用（内核用 relaxed 原子量，不拿锁）。
 *
 * 位置契约（集成方负责）：[feed] 的 startFrame 是这块第一帧在整曲中的
 * 绝对帧位置。音频管线本身只知"块"不知绝对位置，须由播放器侧推算
 * （见协调者集成说明）；位置误差只会让峰值落进相邻桶，不会崩。
 *
 * [totalFrames] 是时长估计：决定桶切分。估计偏大尾部桶永远未知、
 * 偏小尾部被裁；拿到更准时长后重建即可（已喂数据不迁移）。
 */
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
        if (NativeAudioBridge.isUsable &&
            totalFrames > 0 &&
            bucketCount in 1..MAX_BUCKET_COUNT &&
            channels in 1..NativeValidate.MAX_CHANNELS
        ) {
            try {
                guard.install(nativeCreate(totalFrames, bucketCount, channels))
            } catch (e: LinkageError) {
                guard.markFatal(e)
            }
        }
        guard.registerForCleanup(this)
    }

    /**
     * 喂一块交错 PCM16。[startFrame] 为第一帧的绝对帧位置，乱序/重叠/
     * 重复喂都安全（同桶取 max，覆盖率不重复计数），越界部分自动裁掉。
     * 缓冲区契约：direct + 小端，[offsetBytes]/[lengthBytes] 为整帧且落在
     * [position, limit] 窗口内，否则返回 0 不进 JNI。
     * @return 实际接受的帧数；0 = 不可用/参数非法
     */
    fun feed(
        buffer: ByteBuffer,
        offsetBytes: Int,
        lengthBytes: Int,
        startFrame: Long,
    ): Int {
        val frameBytes = channels * 2
        if (lengthBytes <= 0 || frameBytes <= 0 || lengthBytes % frameBytes != 0) return 0
        if (!NativeValidate.isUsableBuffer(buffer, writable = false)) return 0
        if (!NativeValidate.rangeWithinWindow(buffer, offsetBytes, lengthBytes)) return 0
        return guard.withHandle {
            nativeFeed(it, buffer, offsetBytes, lengthBytes, startFrame, channels)
        } ?: 0
    }

    /**
     * 写出每桶峰值（0..1，未知桶为 [UNKNOWN_PEAK]）与每桶覆盖率（0..1，
     * 分辨率 1/16 桶）到调用方数组（容量须 >= [bucketCount]，可复用免分配）。
     * @return 全局覆盖率 0..1；-1 = 不可用/数组太小
     */
    fun snapshotInto(peaks: FloatArray, bucketCoverage: FloatArray): Float {
        if (peaks.size < bucketCount || bucketCoverage.size < bucketCount) return -1f
        return guard.withHandle { nativeSnapshot(it, peaks, bucketCoverage) } ?: -1f
    }

    /** 一次性快照（分配新数组，UI 低频调用够用）；不可用返回 null */
    fun snapshot(): WaveformSnapshot? {
        val peaks = FloatArray(bucketCount)
        val bucketCoverage = FloatArray(bucketCount)
        val coverage = snapshotInto(peaks, bucketCoverage)
        return if (coverage < 0f) null else WaveformSnapshot(peaks, bucketCoverage, coverage)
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
            totalFrames = if (durationMs > 0 && sampleRate > 0) {
                durationMs * sampleRate / 1000
            } else {
                0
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
