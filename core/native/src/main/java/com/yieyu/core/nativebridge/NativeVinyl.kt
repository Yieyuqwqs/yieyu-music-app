package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/** 模拟黑胶 / 胆机（味精）的 Kotlin 门面。内核是 C++17（dsp/vinyl.h），
 * C ABI 在 dsp/vinyl_abi.h，这里只负责句柄生命周期与参数转发，不做任何 DSP。 */
class NativeVinyl(
    val sampleRate: Int,
    val channels: Int,
) : Closeable {

    private val guard = NativeHandleGuard { handle -> nativeDestroy(handle) }

    val isReady: Boolean get() = guard.isReady

    /** 致命 JNI 错误（缺符号等），null = 正常 */
    val fatalError: String? get() = guard.fatalError

    init {
        guard.installIf(
            NativeAudioBridge.isUsable &&
            NativeValidate.validRateChannels(sampleRate, channels),
        ) { nativeCreate(sampleRate, channels) }
        guard.registerForCleanup(this)
    }

    /** 强度 0..1；NaN/±Inf 回退默认强度（coerceIn 挡不住 NaN） */
    fun setAmount(amount: Float): Boolean {
        val sanitized = NativeValidate.clampFinite(
            amount, 0f, 1f, NativeValidate.DEFAULT_VINYL_AMOUNT,
        )
        return guard.withHandle { nativeSetAmount(it, sanitized) } != null
    }

    fun setFlags(
        tube: Boolean = true,
        noise: Boolean = true,
        wow: Boolean = true,
        quality: Boolean = true,
        lpf: Boolean = true,
        enabled: Boolean = false,
    ): Boolean = guard.withHandle { handle ->
        nativeSetFlags(
            handle,
            NativeValidate.nativeFlag(tube),
            NativeValidate.nativeFlag(noise),
            NativeValidate.nativeFlag(wow),
            NativeValidate.nativeFlag(quality),
            NativeValidate.nativeFlag(lpf),
            NativeValidate.nativeFlag(enabled),
        )
    } != null

    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /** 音频线程调用。要求两个 direct 小端 buffer，返回处理帧数。关闭状态（enabled=false
     * ）时 C 侧只做 memcpy，输出与输入逐字节一致。参数非法返回 0，调用方必须回退。 */
    fun process(input: ByteBuffer, output: ByteBuffer, sampleCount: Int): Int {
        return NativeValidate.validPcm16Process(input, output, sampleCount, channels)
            .whenValid(0) {
                guard.withHandle { handle ->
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
    }

    override fun close() {
        guard.close()
    }

    private external fun nativeCreate(sampleRate: Int, channels: Int): Long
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

    companion object {
        init { NativeBindTable.ensure() }
        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
