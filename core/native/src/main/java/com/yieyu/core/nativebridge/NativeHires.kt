package com.yieyu.core.nativebridge

import java.nio.ByteBuffer

/**
 * 升频（多相 Blackman sinc）的 JNI 外壳。
 *
 * 用来把 PCM16 从源采样率重采样到更高输出率（典型 44.1k → 96k/192k）。
 * 内核实现在 `dsp/hires.h`：预生成 L 个相位的 48 抽头核，逐输出样本乘加，
 * 热路径不分配内存。
 *
 * 用法：创建一次，`process` 反复调用；采样率变了就重建。
 *
 * 降级契约：so 未加载 / 缺符号 / 参数非法时构造**不抛异常**，
 * [isReady] 为 false，调用方据此直通。参数范围与 native configure 一致：
 * 采样率 8000..384000、声道 1..2、输入率 != 输出率。
 *
 * 缓冲区契约：direct + 小端；从各自 position 起读 [inputFrames] 帧、
 * 向 output position 起最多写 [outCapacityFrames] 帧，字节数不得超过
 * 两边 remaining，否则返回 0 不进 JNI。
 */
class NativeHires(
    val inRate: Int,
    val channels: Int,
    val outRate: Int,
) : AutoCloseable {

    private val guard = NativeHandleGuard { handle -> nativeDestroy(handle) }

    val isReady: Boolean get() = guard.isReady

    /** 致命 JNI 错误（缺符号等），null = 正常 */
    val fatalError: String? get() = guard.fatalError

    val outputRate: Int
        get() = guard.withHandle { nativeOutRate(it) } ?: 0

    val inputRate: Int
        get() = guard.withHandle { nativeInRate(it) } ?: 0

    init {
        if (NativeAudioBridge.isUsable && validParams(inRate, channels, outRate)) {
            try {
                guard.install(nativeCreate(inRate, channels, outRate))
            } catch (e: LinkageError) {
                guard.markFatal(e)
            }
        }
        guard.registerForCleanup(this)
    }

    /** 给定输入帧数，最多会产生多少输出帧（据此分配输出缓冲）；非法输入返回 0 */
    fun maxFrames(inFrames: Int): Int {
        if (inFrames <= 0) return 0
        val result = guard.withHandle { nativeMaxFrames(it, inFrames) } ?: 0
        return result.coerceAtLeast(0)
    }

    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /**
     * 重采样。
     * @return 实际写出的帧数；0 表示没有输出（参数非法/缓冲不够/还没攒够历史）。
     *         outCapacityFrames<=0 时不进 JNI、也不消费输入。
     */
    fun process(
        input: ByteBuffer,
        inputFrames: Int,
        output: ByteBuffer,
        outCapacityFrames: Int,
    ): Int {
        if (inputFrames <= 0 || outCapacityFrames <= 0 || channels <= 0) return 0
        if (!NativeValidate.isUsableBuffer(input, writable = false) ||
            !NativeValidate.isUsableBuffer(output, writable = true)
        ) {
            return 0
        }
        val frameBytes = channels.toLong() * 2L
        if (inputFrames.toLong() * frameBytes > input.remaining() ||
            outCapacityFrames.toLong() * frameBytes > output.remaining()
        ) {
            return 0
        }
        val inWindow = NativeValidate.windowBuffer(
            input, (inputFrames.toLong() * frameBytes).toInt(),
        )
        val outWindow = NativeValidate.windowBuffer(
            output, (outCapacityFrames.toLong() * frameBytes).toInt(),
        )
        val produced = guard.withHandle { handle ->
            nativeProcess(handle, inWindow, inputFrames, outWindow, outCapacityFrames)
        } ?: 0
        // native 回报超出容量的帧数时整块作废，避免调用方读未写区域
        return if (produced in 0..outCapacityFrames) produced else 0
    }

    /** 诊断：[就绪, 相位数, 输入率, 输出率] */
    fun debug(): IntArray {
        val values = IntArray(4)
        guard.withHandle { nativeDebug(it, values) }
        return values
    }

    override fun close() {
        guard.close()
    }

    private external fun nativeCreate(inRate: Int, channels: Int, outRate: Int): Long
    private external fun nativeReset(handle: Long)
    private external fun nativeMaxFrames(handle: Long, inFrames: Int): Int
    private external fun nativeProcess(
        handle: Long,
        input: ByteBuffer,
        inputFrames: Int,
        output: ByteBuffer,
        outCapacityFrames: Int,
    ): Int

    private external fun nativeDebug(handle: Long, out: IntArray)
    private external fun nativeOutRate(handle: Long): Int
    private external fun nativeInRate(handle: Long): Int

    companion object {
        /** 与 native HiresCore.configure 的范围一致，Kotlin 侧先挡 */
        internal fun validParams(inRate: Int, channels: Int, outRate: Int): Boolean =
            inRate in 8_000..384_000 &&
                outRate in 8_000..384_000 &&
                channels in 1..2 &&
                inRate != outRate

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
