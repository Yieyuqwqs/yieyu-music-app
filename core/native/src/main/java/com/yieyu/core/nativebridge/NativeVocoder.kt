package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/** 高质量变调/变速（相位声码器）的 Kotlin 门面。内核是 C++17 STFT 相位声码器 + 重采样（
 * dsp/vocoder.h）， C ABI 在 dsp/vocoder_abi.h。 */
class NativeVocoder(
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

    /** speed 0.5..2.0、pitchRatio 2^(-6/12)..2^(+6/12)；有限值钳制，
     * 非有限或 so 不可用返回 false 且不改旧值。两者都距 1 不足 0.001 时内核吸附为直通。 */
    fun setSpeedPitch(speed: Float, pitchRatio: Float): Boolean {
        val safeSpeed = speed.finiteCoercedOrNull(MIN_SPEED, MAX_SPEED) ?: return false
        val safePitch = pitchRatio.finiteCoercedOrNull(MIN_PITCH, MAX_PITCH) ?: return false
        return guard.withHandle { handle ->
            nativeSetSpeedPitch(handle, safeSpeed, safePitch) == 1
        } == true
    }

    /** 清空延迟线/相位/OLA（seek/切歌时调；只置标志，音频线程真清） */
    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /** 输入结束：之后 [pull] 排空尾巴至目标总帧数，[ended] 随后为真 */
    fun finish(): Boolean =
        guard.withHandle { nativeFinish(it) } != null

    fun ended(): Boolean =
        guard.withHandle { nativeEnded(it) == 1 } ?: true

    /** 固定延迟帧数；直通为 0，so 不可用返回 -1（如实标注，不编造 0） */
    fun latencyFrames(): Int =
        guard.withHandle { nativeLatencyFrames(it) } ?: -1

    /** 音频线程调用：喂入 [frames] 帧，返回消费帧数（环满时部分消费，
     * 调用方 [pull] 排空后再喂剩余）。参数非法/so 不可用返回 0。 */
    fun push(input: ByteBuffer, frames: Int): Int =
        validStream(input, frames, writable = false).whenValid(0) {
            val sampleCount = (frames.toLong() * channels).toInt()
            guard.withHandle { handle ->
                nativePush(handle, input, input.position() / 2, sampleCount, channels)
            } ?: 0
        }

    /** 音频线程调用：最多取出 [maxFrames] 帧，返回产出帧数。finish 后排空至目标总帧数（时长精确），
     * ended 后恒返回 0。 */
    fun pull(output: ByteBuffer, maxFrames: Int): Int =
        validStream(output, maxFrames, writable = true).whenValid(0) {
            val sampleCount = (maxFrames.toLong() * channels).toInt()
            guard.withHandle { handle ->
                nativePull(handle, output, output.position() / 2, sampleCount, channels)
            } ?: 0
        }

    /** push/pull 共用入参契约：帧数/声道为正、缓冲可用、样本对齐、剩余字节够整块 */
    private fun validStream(buffer: ByteBuffer, frames: Int, writable: Boolean): Boolean {
        val sampleCount = frames.toLong() * channels
        return frames > 0 && channels > 0 &&
            NativeValidate.isUsableBuffer(buffer, writable) &&
            buffer.position() % 2 == 0 &&
            sampleCount <= Int.MAX_VALUE && sampleCount * 2 <= buffer.remaining()
    }

    override fun close() {
        guard.close()
    }

    private external fun nativeCreate(sampleRate: Int, channels: Int): Long
    private external fun nativeSetSpeedPitch(
        handle: Long,
        speed: Float,
        pitchRatio: Float,
    ): Int
    private external fun nativeReset(handle: Long)
    private external fun nativeFinish(handle: Long)
    private external fun nativeEnded(handle: Long): Int
    private external fun nativeLatencyFrames(handle: Long): Int
    private external fun nativePush(
        handle: Long,
        input: ByteBuffer,
        inputOffsetSamples: Int,
        sampleCount: Int,
        channels: Int,
    ): Int
    private external fun nativePull(
        handle: Long,
        output: ByteBuffer,
        outputOffsetSamples: Int,
        maxSampleCount: Int,
        channels: Int,
    ): Int

    companion object {
        init { NativeBindTable.ensure() }
        const val MIN_SPEED = 0.5f
        const val MAX_SPEED = 2.0f
        /** ±6 半音 */
        const val MIN_PITCH = 0.70710678f
        const val MAX_PITCH = 1.41421356f

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
