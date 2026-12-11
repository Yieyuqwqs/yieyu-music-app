package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/** 8D 旋转独立句柄（会话内接线走 NativeAudioSession.setOrbit8d） */
class NativeOrbit8d(
    val sampleRate: Int,
    val channels: Int,
) : Closeable {

    private val guard = NativeHandleGuard { handle -> nativeDestroy(handle) }

    val isReady: Boolean get() = guard.isReady

    init {
        if (NativeAudioBridge.isUsable &&
            NativeValidate.validRateChannels(sampleRate, channels)
        ) {
            try {
                guard.install(nativeCreate(sampleRate, channels))
            } catch (e: LinkageError) {
                guard.markFatal(e)
            }
        }
        guard.registerForCleanup(this)
    }

    /** 速度 Hz（0.02..0.5）+ 强度 0..1；非有限拒绝 */
    fun setParams(speedHz: Float, strength: Float): Boolean {
        if (!speedHz.isFinite() || !strength.isFinite()) return false
        val speed = speedHz.coerceIn(MIN_SPEED_HZ, MAX_SPEED_HZ)
        val amount = strength.coerceIn(0f, 1f)
        return guard.withHandle { nativeSetParams(it, speed, amount) == 1 } == true
    }

    fun reset(): Boolean = guard.withHandle { nativeReset(it) } != null

    fun process(input: ByteBuffer, output: ByteBuffer, sampleCount: Int): Int {
        if (sampleCount <= 0 || channels <= 0 || sampleCount % channels != 0) return 0
        if (!NativeValidate.isUsableBuffer(input, writable = false) ||
            !NativeValidate.isUsableBuffer(output, writable = true)
        ) {
            return 0
        }
        if (input.position() % 2 != 0 || output.position() % 2 != 0) return 0
        val lengthBytes = sampleCount.toLong() * 2L
        if (lengthBytes > input.remaining() || lengthBytes > output.remaining()) return 0
        return guard.withHandle { handle ->
            nativeProcess(
                handle, input, input.position() / 2,
                output, output.position() / 2, sampleCount,
            )
        } ?: 0
    }

    override fun close() = guard.close()

    private external fun nativeCreate(sampleRate: Int, channels: Int): Long
    private external fun nativeSetParams(handle: Long, speedHz: Float, strength: Float): Int
    private external fun nativeReset(handle: Long)
    private external fun nativeProcess(
        handle: Long,
        input: ByteBuffer,
        inputOffsetSamples: Int,
        output: ByteBuffer,
        outputOffsetSamples: Int,
        sampleCount: Int,
    ): Int

    companion object {
        const val MIN_SPEED_HZ = 0.02f
        const val MAX_SPEED_HZ = 0.5f
        const val DEFAULT_SPEED_HZ = 0.08f
        const val DEFAULT_STRENGTH = 0.8f

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
