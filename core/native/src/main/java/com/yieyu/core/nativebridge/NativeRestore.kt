package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/** 修复内核（去削波 + 降噪）的 Kotlin 门面。 */
class NativeRestore(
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

    /** 整组设置：去削波开关+强度、降噪开关+强度（强度 0..1，有限值夹取）。任一强度非有限或 so 不可用返回
     * false 且不改旧值。 */
    fun setParams(
        declipEnabled: Boolean,
        declipStrength: Float,
        denoiseEnabled: Boolean,
        denoiseStrength: Float,
    ): Boolean {
        val declip = declipStrength.finiteCoercedOrNull(0f, 1f) ?: return false
        val denoise = denoiseStrength.finiteCoercedOrNull(0f, 1f) ?: return false
        return guard.withHandle {
            nativeSetParams(it, declipEnabled, declip, denoiseEnabled, denoise) == 1
        } == true
    }

    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /** 固定延迟帧数；so 不可用返回 -1（如实标注，不编造 0） */
    fun latencyFrames(): Int =
        guard.withHandle { nativeLatencyFrames(it) } ?: -1

    /** 音频线程调用。要求两个 direct 小端 buffer（可为同一 buffer 就地处理），返回处理帧数。 */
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
        declipEnabled: Boolean,
        declipStrength: Float,
        denoiseEnabled: Boolean,
        denoiseStrength: Float,
    ): Int
    private external fun nativeReset(handle: Long)
    private external fun nativeLatencyFrames(handle: Long): Int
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
        /** 去削波强度默认：门限贴峰值 92.5%，修复混合 70%，不激进 */
        const val DEFAULT_DECLIP_STRENGTH = 0.7f

        /** 降噪强度默认：最大压制约 -7dB，弱细节不至于被吃掉 */
        const val DEFAULT_DENOISE_STRENGTH = 0.5f

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
