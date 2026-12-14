package com.yieyu.core.nativebridge

import java.io.Closeable

/**
 * AI 分轨推理门面：一个实例 = 一个 ONNX 模型会话（人声/伴奏各一个）。
 * 运行时是随包内置的 onnxruntime-mobile，native 侧 dlopen 走 C API；
 * 本模块不依赖其 AAR，库由 app 打包带入，缺失时 [error] 如实报错不崩。
 *
 * 数据口径（Spleeter）：幅度谱 [2 声道][512 帧][1024 bin] 进、
 * 同尺寸估计幅度出；STFT/ISTFT 与 Wiener 掩码、限幅都在 native。
 * 状态码：0 成功，-1 参数、-2 运行时加载、-3 模型加载、-4 推理、
 * -5 输出形状、-6 JNI 数组；消息见 [lastError]。
 */
class NativeStem(
    modelPath: String,
    threads: Int,
) : Closeable {

    private val guard = NativeHandleGuard { handle -> nativeDestroy(handle) }

    val isReady: Boolean get() = guard.isReady

    /** 创建失败的原因（运行时缺失/模型坏/形状不对），成功为 null */
    val error: String?

    init {
        var failure: String? = ortLoadError
        var created = false
        if (failure == null && NativeAudioBridge.isUsable) {
            try {
                guard.install(nativeCreate(modelPath, threads.coerceIn(1, 8)))
                created = guard.isReady
                failure = if (created) null else lastError()
            } catch (e: LinkageError) {
                guard.markFatal(e)
                failure = e.message ?: e.javaClass.simpleName
            }
        }
        error = if (created) {
            null
        } else {
            failure ?: NativeAudioBridge.loadError() ?: "原生库不可用"
        }
        guard.registerForCleanup(this)
    }

    /** 跑一块幅度谱：[input]/[output] 均为 [SPEC_SIZE]，返回状态码。 */
    fun runChunk(input: FloatArray, output: FloatArray): Int {
        val sized = input.size == SPEC_SIZE && output.size == SPEC_SIZE
        return if (sized) {
            guard.withHandle { nativeRunChunk(it, input, output) } ?: STATUS_INVALID_ARG
        } else {
            STATUS_INVALID_ARG
        }
    }

    override fun close() {
        guard.close()
    }

    private external fun nativeCreate(modelPath: String, threads: Int): Long
    private external fun nativeRunChunk(
        handle: Long,
        input: FloatArray,
        output: FloatArray,
    ): Int

    companion object {
        const val CHANNELS = 2
        const val FRAMES_PER_CHUNK = 512
        const val BINS = 1024
        const val SPEC_SIZE = CHANNELS * FRAMES_PER_CHUNK * BINS
        const val HOP = 1024
        const val FFT_SIZE = 4096

        /** 一块推进的样本数/声道（512 帧 * hop） */
        const val CHUNK_ADVANCE = FRAMES_PER_CHUNK * HOP

        /** 一块 STFT 需要的样本数/声道（末帧窗尾多 3072） */
        const val CHUNK_SAMPLES = (FRAMES_PER_CHUNK - 1) * HOP + FFT_SIZE
        const val CARRY_SAMPLES = CHUNK_SAMPLES - CHUNK_ADVANCE

        const val STATUS_OK = 0
        const val STATUS_INVALID_ARG = -1

        /** libonnxruntime.so 加载错误，null = 已加载（或尚未尝试创建会话） */
        private val ortLoadError: String? = try {
            System.loadLibrary("onnxruntime")
            null
        } catch (e: LinkageError) {
            "ONNX Runtime 未随包或 ABI 不匹配：${e.message ?: e.javaClass.simpleName}"
        }

        /** 最近一次 native 失败的消息（thread_local，须在失败的同一线程取） */
        fun lastError(): String =
            if (NativeAudioBridge.isUsable) {
                try {
                    nativeLastError().ifBlank { "未知错误" }
                } catch (e: LinkageError) {
                    e.message ?: e.javaClass.simpleName
                }
            } else {
                NativeAudioBridge.loadError() ?: "原生库不可用"
            }

        /**
         * 一块 planar 时域（[2][CHUNK_SAMPLES]）-> 幅度谱 + 复数谱
         * （三者均为 [SPEC_SIZE] 同布局）。返回状态码。
         */
        fun stft(
            planar: FloatArray,
            magnitude: FloatArray,
            real: FloatArray,
            imag: FloatArray,
        ): Int = guardedDsp(
            planar.size == CHANNELS * CHUNK_SAMPLES &&
                magnitude.size == SPEC_SIZE &&
                real.size == SPEC_SIZE &&
                imag.size == SPEC_SIZE,
        ) { nativeStft(planar, magnitude, real, imag) }

        /**
         * 双轨估计幅度 -> Wiener 掩码 -> ISTFT，输出 planar
         * [2][CHUNK_ADVANCE] 双轨（已限幅）；carry/normCarry 跨块承接
         * 窗尾重叠（首块传全零，长度 [CHANNELS]*[CARRY_SAMPLES] /
         * [CARRY_SAMPLES]）。返回状态码。
         */
        fun istftPair(
            real: FloatArray,
            imag: FloatArray,
            estimateVocals: FloatArray,
            estimateAccompaniment: FloatArray,
            carryVocals: FloatArray,
            carryAccompaniment: FloatArray,
            normCarry: FloatArray,
            outVocals: FloatArray,
            outAccompaniment: FloatArray,
        ): Int = guardedDsp(
            real.size == SPEC_SIZE && imag.size == SPEC_SIZE &&
                estimateVocals.size == SPEC_SIZE &&
                estimateAccompaniment.size == SPEC_SIZE &&
                carryVocals.size == CHANNELS * CARRY_SAMPLES &&
                carryAccompaniment.size == CHANNELS * CARRY_SAMPLES &&
                normCarry.size == CARRY_SAMPLES &&
                outVocals.size == CHANNELS * CHUNK_ADVANCE &&
                outAccompaniment.size == CHANNELS * CHUNK_ADVANCE,
        ) {
            nativeIstftPair(
                real, imag, estimateVocals, estimateAccompaniment,
                carryVocals, carryAccompaniment, normCarry,
                outVocals, outAccompaniment,
            )
        }

        private fun guardedDsp(sized: Boolean, call: () -> Int): Int =
            if (sized && NativeAudioBridge.isUsable) {
                try {
                    call()
                } catch (e: LinkageError) {
                    STATUS_INVALID_ARG
                }
            } else {
                STATUS_INVALID_ARG
            }

        @JvmStatic
        private external fun nativeDestroy(handle: Long)

        @JvmStatic
        private external fun nativeLastError(): String

        @JvmStatic
        private external fun nativeStft(
            planar: FloatArray,
            magnitude: FloatArray,
            real: FloatArray,
            imag: FloatArray,
        ): Int

        @JvmStatic
        private external fun nativeIstftPair(
            real: FloatArray,
            imag: FloatArray,
            estimateVocals: FloatArray,
            estimateAccompaniment: FloatArray,
            carryVocals: FloatArray,
            carryAccompaniment: FloatArray,
            normCarry: FloatArray,
            outVocals: FloatArray,
            outAccompaniment: FloatArray,
        ): Int
    }
}
