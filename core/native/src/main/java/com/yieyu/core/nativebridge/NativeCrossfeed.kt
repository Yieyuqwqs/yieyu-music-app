package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/**
 * Crossfeed（BS2B 式耳机串音）的 Kotlin 门面。
 *
 * 内核是 C++17 中/侧分解串音（dsp/crossfeed.h）：对侧信号经
 * 700Hz 一阶低通 + 约 0.27ms 延迟混入本侧，模拟扬声器听音的
 * 耳间串扰。中置内容（L==R，含单声道素材）数学上恒等、逐字节
 * 原样；强度 0 逐字节直通。这里只负责句柄与参数转发，不做 DSP。
 *
 * 音频线程只调 [process]，内部零分配。句柄由 [NativeHandleGuard]
 * 守卫。缓冲区契约同 [NativeVocal]：direct + 小端，position
 * 样本对齐，sampleCount 为 channels 整数倍且不超 remaining，
 * 否则返回 0 不进 JNI。input 与 output 可以是同一 buffer。
 */
class NativeCrossfeed(
    val sampleRate: Int,
    val channels: Int,
) : Closeable {

    private val guard = NativeHandleGuard { handle -> nativeDestroy(handle) }

    val isReady: Boolean get() = guard.isReady

    /** 致命 JNI 错误（缺符号等），null = 正常 */
    val fatalError: String? get() = guard.fatalError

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

    /** 强度 0..1（有限值自动夹取）；NaN/±Inf 或 so 不可用返回 false 且不改旧值 */
    fun setStrength(strength: Float): Boolean {
        if (!strength.isFinite()) return false
        val sanitized = strength.coerceIn(0f, 1f)
        return guard.withHandle { nativeSetStrength(it, sanitized) == 1 } == true
    }

    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /** 串音延迟样本数（约 0.27ms）；so 不可用返回 -1（如实标注，不编造 0） */
    fun delaySamples(): Int =
        guard.withHandle { nativeDelaySamples(it) } ?: -1

    /**
     * 音频线程调用。返回处理帧数；强度 0/单声道/中置内容逐字节直通。
     * 参数非法或 so 不可用返回 0，调用方必须回退。
     */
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
                handle,
                input,
                input.position() / 2,
                output,
                output.position() / 2,
                sampleCount,
            )
        } ?: 0
    }

    override fun close() {
        guard.close()
    }

    private external fun nativeCreate(sampleRate: Int, channels: Int): Long
    private external fun nativeSetStrength(handle: Long, strength: Float): Int
    private external fun nativeReset(handle: Long)
    private external fun nativeDelaySamples(handle: Long): Int
    private external fun nativeProcess(
        handle: Long,
        input: ByteBuffer,
        inputOffsetSamples: Int,
        output: ByteBuffer,
        outputOffsetSamples: Int,
        sampleCount: Int,
    ): Int

    companion object {
        /** 弱/中/强三档强度（UI 芯片映射；内核接受 0..1 连续值） */
        const val STRENGTH_WEAK = 0.35f
        const val STRENGTH_MEDIUM = 0.65f
        const val STRENGTH_STRONG = 1.0f

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
