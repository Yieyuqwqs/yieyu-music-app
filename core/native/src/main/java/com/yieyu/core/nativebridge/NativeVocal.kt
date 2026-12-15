package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/** 人声消除 / 伴奏 + 人声增强的 Kotlin 门面。 */
class NativeVocal(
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

    /** 设置模式：[MODE_ORIGINAL] 原唱直通 / [MODE_ACCOMPANIMENT] 伴奏 /[
     * MODE_ENHANCE] 人声增强。非法值或 so 不可用返回 false 且不改旧值。 */
    fun setMode(mode: Int): Boolean =
        (mode in MODE_ORIGINAL..MODE_ENHANCE).whenValid(false) {
            guard.withHandle { nativeSetMode(it, mode) == 1 } == true
        }

    /** 强度 0..1（有限值自动夹取）；NaN/±Inf 或 so 不可用返回 false 且不改旧值 */
    fun setStrength(strength: Float): Boolean {
        val sanitized = strength.finiteCoercedOrNull(0f, 1f) ?: return false
        return guard.withHandle { nativeSetStrength(it, sanitized) == 1 } == true
    }

    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /** 固定延迟帧数；so 不可用返回 -1（如实标注，不编造 0） */
    fun latencyFrames(): Int =
        guard.withHandle { nativeLatencyFrames(it) } ?: -1

    /** 是否具备分离条件（声道 ≥2）；单声道或 so 不可用为 false */
    fun canSeparate(): Boolean =
        guard.withHandle { nativeCanSeparate(it) == 1 } == true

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
    private external fun nativeSetMode(handle: Long, mode: Int): Int
    private external fun nativeSetStrength(handle: Long, strength: Float): Int
    private external fun nativeReset(handle: Long)
    private external fun nativeLatencyFrames(handle: Long): Int
    private external fun nativeCanSeparate(handle: Long): Int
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
        const val MODE_ORIGINAL = 0
        const val MODE_ACCOMPANIMENT = 1
        const val MODE_ENHANCE = 2

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
