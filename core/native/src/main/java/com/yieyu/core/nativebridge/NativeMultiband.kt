package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/** 四段压缩 + 激励器的 Kotlin 门面。 */
class NativeMultiband(
    val sampleRate: Int,
    val channels: Int,
) : Closeable {

    /** 一组显式参数。段序恒为 0 低频(<200Hz) 1 中低(200-1k) 2 中高(1k-4k) 3 高频
     * (>4k)。数组恒 4 个（[normalized] 补齐/钳制）。 */
    data class Params(
        val gainDb: List<Float> = List(BANDS) { 0f },
        val thresholdDb: List<Float> = List(BANDS) { 0f },
        val ratio: List<Float> = List(BANDS) { 1f },
        val exciter: Float = 0f,
    ) {
        /** 钳制全部数值：非有限回退平坦值，绝不把非法值喂给 native */
        fun normalized(): Params = Params(
            gainDb = List(BANDS) { i ->
                NativeValidate.clampFinite(gainDb.getOrNull(i) ?: 0f, -12f, 12f, 0f)
            },
            thresholdDb = List(BANDS) { i ->
                NativeValidate.clampFinite(
                    thresholdDb.getOrNull(i) ?: 0f, -48f, 0f, 0f,
                )
            },
            ratio = List(BANDS) { i ->
                NativeValidate.clampFinite(ratio.getOrNull(i) ?: 1f, 1f, 20f, 1f)
            },
            exciter = NativeValidate.clampFinite(exciter, 0f, 1f, 0f),
        )
    }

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

    /** 整组下发开关 + 参数（先参数后开关，参数被拒时开关也不动）。参数先 [Params.normalized]，
     * so 不可用返回 false 且不改旧值。 */
    fun setParams(enabled: Boolean, params: Params): Boolean {
        val safe = params.normalized()
        return guard.withHandle { handle ->
            nativeSetParams(
                handle,
                enabled,
                safe.gainDb.toFloatArray(),
                safe.thresholdDb.toFloatArray(),
                safe.ratio.toFloatArray(),
                safe.exciter,
            ) == 1
        } == true
    }

    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /** 音频线程调用。返回处理帧数；关闭时逐字节直通。参数非法或 so 不可用返回 0，调用方必须回退。 */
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
        gainDb: FloatArray,
        thresholdDb: FloatArray,
        ratio: FloatArray,
        exciter: Float,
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
        const val BANDS = 4
        const val PRESET_FLAT = 0
        const val PRESET_BASS = 1
        const val PRESET_VOCAL = 2
        const val PRESET_AIR = 3
        const val PRESET_COUNT = 4

        /** 读内核预设表（唯一数据源）。so 不可用/编号非法返回 null， UI 据此如实标注不可用，
         * 不编造预设数值。 */
        fun presetParams(preset: Int): Params? =
            (preset in 0 until PRESET_COUNT && NativeAudioBridge.isUsable)
                .whenValid(null) {
                    val out = FloatArray(13)
                    val ok = try {
                        nativePresetParams(preset, out) == 1
                    } catch (e: LinkageError) {
                        false
                    }
                    ok.takeIf { it }?.let {
                        Params(
                            gainDb = out.slice(0 until BANDS),
                            thresholdDb = out.slice(BANDS until 2 * BANDS),
                            ratio = out.slice(2 * BANDS until 3 * BANDS),
                            exciter = out[12],
                        ).normalized()
                    }
                }

        @JvmStatic
        private external fun nativePresetParams(preset: Int, out: FloatArray): Int

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
