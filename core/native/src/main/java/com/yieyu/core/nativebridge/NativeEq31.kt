package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/**
 * 31 段均衡器（纯 C++ 内核 `dsp/eq31.h`，迁移自 Yieyu-music-lxsp）。
 *
 * 数据通路：Media3 的 DirectByteBuffer → C ABI → 平面 float → 内核 → 回交错 PCM16。
 * **样本不经过 Kotlin 数组**，Kotlin 这层只传地址和参数。
 *
 * 内核本身的几个关键行为（迁过来时保留）：
 * - 只处理真正在起作用的频段；增益为 0 且状态衰减完的分节直接跳过
 * - 参数在 dB 域平滑（约 30ms），不会因为拖动滑块产生爆音
 * - 开关 EQ 走干湿交叉淡变，不是硬切
 * - NaN / ±Inf / 越界值一律夹回合法范围
 */
class NativeEq31(
    val sampleRate: Int,
    val channels: Int,
) : Closeable {

    private var handle: Long = 0L

    val isReady: Boolean get() = handle != 0L

    init {
        if (NativeAudioBridge.isAvailable && sampleRate > 0 && channels > 0) {
            handle = nativeCreate(sampleRate, channels)
        }
    }

    /** 31 段增益（dB）。不足 31 个按 0dB 补齐，超过忽略 */
    fun setGains31(gainsDb: FloatArray) {
        if (handle != 0L && gainsDb.isNotEmpty()) nativeSetGains31(handle, gainsDb)
    }

    /** 段数：10 / 31 / 0（关） */
    fun setBands(bands: Int) {
        if (handle != 0L) nativeSetBands(handle, bands)
    }

    fun setEnabled(enabled: Boolean) {
        if (handle != 0L) nativeSetEnabled(handle, enabled)
    }

    fun setHeadroom(enabled: Boolean) {
        if (handle != 0L) nativeSetHeadroom(handle, enabled)
    }

    fun reset() {
        if (handle != 0L) nativeReset(handle)
    }

    /**
     * 处理一块交错 PCM16（in/out 可以是同一块）。
     *
     * 返回 0 表示"这条路不可用"（so 未加载 / 非 direct buffer / 会话没建起来），
     * 调用方必须回退，不能当作处理成功。
     */
    fun process(input: ByteBuffer, output: ByteBuffer, lengthBytes: Int): Int {
        if (handle == 0L || lengthBytes <= 0) return 0
        if (!input.isDirect || !output.isDirect) return 0
        return nativeProcess(handle, input, output, lengthBytes)
    }

    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    private external fun nativeCreate(sampleRate: Int, channels: Int): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeSetGains31(handle: Long, gainsDb: FloatArray)
    private external fun nativeSetBands(handle: Long, bands: Int)
    private external fun nativeSetEnabled(handle: Long, enabled: Boolean)
    private external fun nativeSetHeadroom(handle: Long, enabled: Boolean)
    private external fun nativeReset(handle: Long)
    private external fun nativeProcess(handle: Long, input: ByteBuffer, output: ByteBuffer, lengthBytes: Int): Int
}
