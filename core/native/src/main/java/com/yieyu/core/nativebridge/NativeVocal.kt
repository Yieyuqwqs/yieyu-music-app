package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/**
 * 人声消除 / 伴奏 + 人声增强的 Kotlin 门面。
 *
 * 内核是 C++17 STFT 中置软掩蔽（dsp/vocal.h），C ABI 在 dsp/vocal_abi.h，
 * 这里只负责句柄生命周期与参数转发，不做任何 DSP。
 * 集成提示（协调者）：CMakeLists 的 yieyu_native 源列表需加入
 * dsp/vocal_abi.cpp 与 dsp/vocal_jni.cpp，否则 [isReady] 恒 false 并
 * 记录 [fatalError]（如实降级，不假装生效）。
 *
 * 延迟：声道 ≥2 时恒为 [latencyFrames] 帧（44.1/48k 为 2048 帧，约 46ms），
 * 与模式/强度无关，原唱直通也走同一延迟线（逐字节干声），模式切换
 * 只有增益平滑、没有时间跳变。单声道无法分离：[canSeparate] 为 false，
 * [process] 逐字节直通且延迟为 0，UI 应据此标注而非假装生效。
 *
 * 音频线程只调 [process]，它内部零分配（缓冲在 create 时备好）。
 * 句柄由 [NativeHandleGuard] 守卫：close 与 process/setter 真互斥，
 * 忘 close 时有兜底回收。
 *
 * 缓冲区契约：direct + 小端；从各自 position 起处理 [sampleCount] 个
 * 交错样本（position 必须样本对齐），sampleCount 必须是 channels 的整数倍
 * 且字节数不超过两边 remaining，否则返回 0 不进 JNI。
 * input 与 output 可以是同一 buffer（就地处理）。
 */
class NativeVocal(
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

    /**
     * 设置模式：[MODE_ORIGINAL] 原唱直通 / [MODE_ACCOMPANIMENT] 伴奏 /
     * [MODE_ENHANCE] 人声增强。非法值或 so 不可用返回 false 且不改旧值。
     */
    fun setMode(mode: Int): Boolean {
        if (mode !in MODE_ORIGINAL..MODE_ENHANCE) return false
        return guard.withHandle { nativeSetMode(it, mode) == 1 } == true
    }

    /** 强度 0..1（有限值自动夹取）；NaN/±Inf 或 so 不可用返回 false 且不改旧值 */
    fun setStrength(strength: Float): Boolean {
        if (!strength.isFinite()) return false
        val sanitized = strength.coerceIn(0f, 1f)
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

    /**
     * 音频线程调用。要求两个 direct 小端 buffer（可为同一 buffer 就地处理），
     * 返回处理帧数。原唱直通 / 强度 0 时输出为延迟 [latencyFrames] 帧的
     * 干声，逐字节一致；单声道逐字节直通且无延迟。
     * 参数非法或 so 不可用返回 0，调用方必须回退。
     */
    fun process(input: ByteBuffer, output: ByteBuffer, sampleCount: Int): Int {
        if (sampleCount <= 0 || channels <= 0 || sampleCount % channels != 0) return 0
        if (!NativeValidate.isUsableBuffer(input, writable = false) ||
            !NativeValidate.isUsableBuffer(output, writable = true)
        ) {
            return 0
        }
        // position 以样本为单位传给 JNI，必须样本对齐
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
        const val MODE_ORIGINAL = 0
        const val MODE_ACCOMPANIMENT = 1
        const val MODE_ENHANCE = 2

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
