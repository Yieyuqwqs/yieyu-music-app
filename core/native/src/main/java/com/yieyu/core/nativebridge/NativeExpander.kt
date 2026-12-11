package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/**
 * 动态范围扩展器（expander）的 Kotlin 门面。
 *
 * 内核是 C++17 声道联动峰值包络 + 6dB 软拐点增益曲线
 * （dsp/expander.h），C ABI 在 dsp/expander_abi.h。
 * 播放链路里它挂在会话效果链上（EQ 之后、多段压缩之前，
 * 见 audio_engine.h），本类供独立测试；参数语义与会话下发一致。
 *
 * 两种模式：向下扩展压低阈值以下（压底噪，最大衰减 30dB），
 * 向上扩展抬高阈值以上（恢复冲击，最大增益 +12dB + 软限幅）。
 * 与多段压缩可共存但方向相反（一个放大动态、一个压小动态），
 * 同时拉满会互相抵消——顺序与取舍在界面如实标注，不做互斥。
 *
 * 关闭时 [process] 逐字节直通，增益为 0dB 的帧逐样本原样。
 * 音频线程只调 [process]，零分配；句柄由 [NativeHandleGuard] 守卫。
 * 缓冲区契约同 [NativeMultiband]：direct + 小端，从 position 起
 * 处理整帧样本，可就地处理。
 */
class NativeExpander(
    val sampleRate: Int,
    val channels: Int,
) : Closeable {

    /** 一组显式参数（[normalized] 钳制到内核合法区间） */
    data class Params(
        /** 0 向下扩展 1 向上扩展 */
        val mode: Int = MODE_DOWNWARD,
        /** 阈值 dB（-60..0） */
        val thresholdDb: Float = DEFAULT_THRESHOLD_DB,
        /** 扩展比率（1..10；1 = 不扩展） */
        val ratio: Float = DEFAULT_RATIO,
        /** 包络上升时间 ms（0.1..100） */
        val attackMs: Float = DEFAULT_ATTACK_MS,
        /** 包络回落时间 ms（10..1000） */
        val releaseMs: Float = DEFAULT_RELEASE_MS,
    ) {
        /** 钳制全部数值：非有限回退默认值，绝不把非法值喂给 native */
        fun normalized(): Params = Params(
            mode = if (mode == MODE_UPWARD) MODE_UPWARD else MODE_DOWNWARD,
            thresholdDb = NativeValidate.clampFinite(
                thresholdDb, MIN_THRESHOLD_DB, MAX_THRESHOLD_DB,
                DEFAULT_THRESHOLD_DB,
            ),
            ratio = NativeValidate.clampFinite(
                ratio, MIN_RATIO, MAX_RATIO, DEFAULT_RATIO,
            ),
            attackMs = NativeValidate.clampFinite(
                attackMs, MIN_ATTACK_MS, MAX_ATTACK_MS, DEFAULT_ATTACK_MS,
            ),
            releaseMs = NativeValidate.clampFinite(
                releaseMs, MIN_RELEASE_MS, MAX_RELEASE_MS, DEFAULT_RELEASE_MS,
            ),
        )
    }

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
     * 整组下发开关 + 参数（先参数后开关，参数被拒时开关也不动）。
     * 参数先 [Params.normalized]，so 不可用返回 false 且不改旧值。
     */
    fun setParams(enabled: Boolean, params: Params): Boolean {
        val safe = params.normalized()
        return guard.withHandle { handle ->
            nativeSetParams(
                handle,
                enabled,
                safe.mode,
                safe.thresholdDb,
                safe.ratio,
                safe.attackMs,
                safe.releaseMs,
            ) == 1
        } == true
    }

    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /**
     * 音频线程调用。返回处理帧数；关闭时逐字节直通。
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
        enabled: Boolean,
        mode: Int,
        thresholdDb: Float,
        ratio: Float,
        attackMs: Float,
        releaseMs: Float,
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
        const val MODE_DOWNWARD = 0
        const val MODE_UPWARD = 1
        const val MIN_THRESHOLD_DB = -60f
        const val MAX_THRESHOLD_DB = 0f
        const val DEFAULT_THRESHOLD_DB = -24f
        const val MIN_RATIO = 1f
        const val MAX_RATIO = 10f
        const val DEFAULT_RATIO = 2f
        const val MIN_ATTACK_MS = 0.1f
        const val MAX_ATTACK_MS = 100f
        const val DEFAULT_ATTACK_MS = 5f
        const val MIN_RELEASE_MS = 10f
        const val MAX_RELEASE_MS = 1000f
        const val DEFAULT_RELEASE_MS = 150f

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
