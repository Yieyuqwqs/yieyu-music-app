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
 */
class NativeHires(inRate: Int, channels: Int, outRate: Int) : AutoCloseable {

    private var handle: Long = nativeCreate(inRate, channels, outRate)

    val isReady: Boolean get() = handle != 0L
    val outputRate: Int get() = if (handle == 0L) 0 else nativeOutRate(handle)
    val inputRate: Int get() = if (handle == 0L) 0 else nativeInRate(handle)

    /** 给定输入帧数，最多会产生多少输出帧（据此分配输出缓冲） */
    fun maxFrames(inFrames: Int): Int = if (handle == 0L) 0 else nativeMaxFrames(handle, inFrames)

    fun reset() {
        if (handle != 0L) nativeReset(handle)
    }

    /**
     * 重采样。
     * @return 实际写出的帧数；0 表示没有输出（缓冲不够或还没攒够历史）
     */
    fun process(input: ByteBuffer, inputFrames: Int, output: ByteBuffer, outCapacityFrames: Int): Int =
        if (handle == 0L) 0 else nativeProcess(handle, input, inputFrames, output, outCapacityFrames)

    /** 诊断：[就绪, 相位数, 输入率, 输出率] */
    fun debug(): IntArray {
        val values = IntArray(4)
        if (handle != 0L) nativeDebug(handle, values)
        return values
    }

    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    private external fun nativeCreate(inRate: Int, channels: Int, outRate: Int): Long

    private external fun nativeDestroy(handle: Long)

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
}
