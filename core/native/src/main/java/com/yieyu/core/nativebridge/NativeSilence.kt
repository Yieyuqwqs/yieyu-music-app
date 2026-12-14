package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/** 首尾静音检测（同一内核）：只给检测结果，跳过/裁剪由播放器接。 */
class NativeSilence(
    val totalFrames: Long,
    val sampleRate: Int,
    val channels: Int,
    thresholdDbfs: Float = DEFAULT_THRESHOLD_DBFS,
    minSilenceMs: Int = DEFAULT_MIN_SILENCE_MS,
    confirmMs: Int = DEFAULT_CONFIRM_MS,
    windowMs: Int = DEFAULT_WINDOW_MS,
) : Closeable {

    private val guard = NativeHandleGuard { handle -> nativeDestroy(handle) }

    val isReady: Boolean get() = guard.isReady
    val fatalError: String? get() = guard.fatalError

    init {
        guard.installIf(
            NativeAudioBridge.isUsable &&
            totalFrames > 0 &&
            NativeValidate.validRateChannels(sampleRate, channels) &&
            minSilenceMs >= 0 &&
            confirmMs >= 0 &&
            windowMs in 1..1000,
        ) {
            nativeCreate(
                totalFrames, sampleRate, channels,
                NativeValidate.clampFinite(
                    thresholdDbfs, -120f, 0f, DEFAULT_THRESHOLD_DBFS,
                ),
                minSilenceMs, confirmMs, windowMs,
            )
        }
        guard.registerForCleanup(this)
    }

    /** 同 [NativeWaveform.feed] 的位置与缓冲区契约 */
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

    fun setThresholdDbfs(thresholdDbfs: Float): Boolean =
        guard.withHandle {
            nativeSetThresholdDbfs(
                it,
                NativeValidate.clampFinite(thresholdDbfs, -120f, 0f, DEFAULT_THRESHOLD_DBFS),
            )
        } != null

    fun setMinSilenceMs(minSilenceMs: Int): Boolean {
        if (minSilenceMs < 0) return false
        return guard.withHandle { nativeSetMinSilenceMs(it, minSilenceMs) } != null
    }

    /** 检测结果；不可用返回 null。帧位置换算 ms：frame * 1000 / sampleRate */
    fun snapshot(): SilenceSnapshot? {
        val frames = LongArray(2)
        val coverage = guard.withHandle { nativeSnapshot(it, frames) } ?: return null
        if (coverage < 0f) return null
        return SilenceSnapshot(
            headSilenceEndFrame = frames[0].takeIf { it >= 0 },
            tailSilenceStartFrame = frames[1].takeIf { it >= 0 },
            coverage = coverage,
        )
    }

    fun reset(): Boolean = guard.withHandle { nativeReset(it) } != null

    override fun close() {
        guard.close()
    }

    private external fun nativeCreate(
        totalFrames: Long,
        sampleRate: Int,
        channels: Int,
        thresholdDbfs: Float,
        minSilenceMs: Int,
        confirmMs: Int,
        windowMs: Int,
    ): Long
    private external fun nativeReset(handle: Long)
    private external fun nativeFeed(
        handle: Long,
        buffer: ByteBuffer,
        offsetBytes: Int,
        lengthBytes: Int,
        startFrame: Long,
        channels: Int,
    ): Int
    private external fun nativeSetThresholdDbfs(handle: Long, thresholdDbfs: Float)
    private external fun nativeSetMinSilenceMs(handle: Long, minSilenceMs: Int)
    private external fun nativeSnapshot(handle: Long, outFrames: LongArray): Float

    companion object {
        const val DEFAULT_THRESHOLD_DBFS = -50f
        const val DEFAULT_MIN_SILENCE_MS = 700
        const val DEFAULT_CONFIRM_MS = 50
        const val DEFAULT_WINDOW_MS = 10

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}

/** 静音检测结果。null = 该端还没测到（未知）；head=0 / tail=totalFrames = 已测且无需裁剪；
 * head=totalFrames 且 tail=0 = 全曲无持续内容。 */
class SilenceSnapshot(
    val headSilenceEndFrame: Long?,
    val tailSilenceStartFrame: Long?,
    val coverage: Float,
)
