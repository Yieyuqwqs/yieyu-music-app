package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/** 空气感激励器的 Kotlin 门面。内核是 C++17 侧链高通+受控饱和+谱折叠+动态高频保护
 * （dsp/air.h），C ABI 在 dsp/air_abi.h。补听感亮度，不是无损还原。 */
class NativeAir(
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

    /** 开关+强度 0..1 整组下发；强度非有限或 so 不可用返回 false 且不改旧值 */
    fun setParams(enabled: Boolean, amount: Float): Boolean {
        val sanitized = amount.finiteCoercedOrNull(0f, 1f) ?: return false
        return guard.withHandle {
            nativeSetParams(it, enabled, sanitized) == 1
        } == true
    }

    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /** 音频线程调用。返回处理帧数；关闭/淡出完成逐字节直通。参数非法或 so 不可用返回 0，
     * 调用方必须回退。 */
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
    private external fun nativeSetParams(
        handle: Long,
        enabled: Boolean,
        amount: Float,
    ): Int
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
        /** 默认强度（与内核 kDefaultAmount 同值，跨层守卫钉住） */
        const val DEFAULT_AMOUNT = 0.5f

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
