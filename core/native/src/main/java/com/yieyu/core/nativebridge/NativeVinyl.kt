package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/**
 * 模拟黑胶 / 胆机（味精）的 Kotlin 门面。
 *
 * 内核是 C++17（dsp/vinyl.h），C ABI 在 dsp/vinyl_abi.h，
 * 这里只负责句柄生命周期与参数转发，不做任何 DSP。
 *
 * 音频线程只调 [process]，它内部零分配（缓冲在 create 时备好）。
 */
class NativeVinyl(
    sampleRate: Int,
    channels: Int,
) : Closeable {

    private var handle: Long = 0L

    val isReady: Boolean get() = handle != 0L

    init {
        if (NativeAudioBridge.isAvailable && sampleRate > 0 && channels > 0) {
            handle = nativeCreate(sampleRate, channels)
        }
    }

    fun setAmount(amount: Float) {
        if (handle != 0L) nativeSetAmount(handle, amount.coerceIn(0f, 1f))
    }

    fun setFlags(
        tube: Boolean = true,
        noise: Boolean = true,
        wow: Boolean = true,
        quality: Boolean = true,
        lpf: Boolean = true,
        enabled: Boolean = false,
    ) {
        if (handle == 0L) return
        nativeSetFlags(
            handle,
            if (tube) 1 else 0,
            if (noise) 1 else 0,
            if (wow) 1 else 0,
            if (quality) 1 else 0,
            if (lpf) 1 else 0,
            if (enabled) 1 else 0,
        )
    }

    fun reset() {
        if (handle != 0L) nativeReset(handle)
    }

    /**
     * 音频线程调用。要求两个 direct buffer，返回处理帧数。
     * 关闭状态（enabled=false）时 C 侧只做 memcpy，输出与输入逐字节一致。
     */
    fun process(input: ByteBuffer, output: ByteBuffer, sampleCount: Int): Int {
        if (handle == 0L) return 0
        if (!input.isDirect || !output.isDirect) return 0
        return nativeProcess(handle, input, 0, output, 0, sampleCount)
    }

    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    private external fun nativeCreate(sampleRate: Int, channels: Int): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeSetAmount(handle: Long, amount: Float)
    private external fun nativeSetFlags(
        handle: Long,
        tube: Int,
        noise: Int,
        wow: Int,
        quality: Int,
        lpf: Int,
        enabled: Int,
    )
    private external fun nativeReset(handle: Long)
    private external fun nativeProcess(
        handle: Long,
        input: ByteBuffer,
        inputOffsetSamples: Int,
        output: ByteBuffer,
        outputOffsetSamples: Int,
        sampleCount: Int,
    ): Int
}
