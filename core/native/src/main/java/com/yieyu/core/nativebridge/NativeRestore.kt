package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/**
 * 修复内核（去削波 + 降噪）的 Kotlin 门面。
 *
 * 内核是 C++17（dsp/restore.h）：去削波在时域检出削波平台并用三次
 * Hermite 插值修复峰顶，降噪是 MCRA 式噪声估计 + 谱减，两者共用一条
 * STFT 延迟线。C ABI 在 dsp/restore_abi.h，这里只负责句柄生命周期与
 * 参数转发，不做任何 DSP。集成提示（协调者）：CMakeLists 的
 * yieyu_native 源列表需加入 dsp/restore_abi.cpp 与 dsp/restore_jni.cpp，
 * 否则 [isReady] 恒 false 并记录 [fatalError]（如实降级，不假装生效）。
 *
 * 延迟：恒为 [latencyFrames] 帧（44.1/48k 为 2048 帧，约 46ms），与
 * 开关/强度无关，两项都关也走同一延迟线（逐字节干声），开关切换只有
 * 干湿平滑、没有时间跳变。去削波开启时湿声整体留约 1.7dB 余量给修复
 * 峰值（强度 1 时），界面须如实标注。单声道照常工作；声道 >2 只修
 * 前两声道，其余走同一延迟线对齐。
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
class NativeRestore(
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
     * 整组设置：去削波开关+强度、降噪开关+强度（强度 0..1，有限值夹取）。
     * 任一强度非有限或 so 不可用返回 false 且不改旧值。
     */
    fun setParams(
        declipEnabled: Boolean,
        declipStrength: Float,
        denoiseEnabled: Boolean,
        denoiseStrength: Float,
    ): Boolean {
        if (!declipStrength.isFinite() || !denoiseStrength.isFinite()) return false
        return guard.withHandle {
            nativeSetParams(
                it,
                declipEnabled,
                declipStrength.coerceIn(0f, 1f),
                denoiseEnabled,
                denoiseStrength.coerceIn(0f, 1f),
            ) == 1
        } == true
    }

    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /** 固定延迟帧数；so 不可用返回 -1（如实标注，不编造 0） */
    fun latencyFrames(): Int =
        guard.withHandle { nativeLatencyFrames(it) } ?: -1

    /**
     * 音频线程调用。要求两个 direct 小端 buffer（可为同一 buffer 就地处理），
     * 返回处理帧数。两项都关/强度 0 且淡出完成后，输出为延迟
     * [latencyFrames] 帧的干声，逐字节一致。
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
        /** 去削波强度默认：门限贴峰值 92.5%，修复混合 70%，不激进 */
        const val DEFAULT_DECLIP_STRENGTH = 0.7f

        /** 降噪强度默认：最大压制约 -7dB，弱细节不至于被吃掉 */
        const val DEFAULT_DENOISE_STRENGTH = 0.5f

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
