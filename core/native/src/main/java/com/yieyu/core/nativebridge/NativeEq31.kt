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
 *
 * 线程/生命周期：句柄由 [NativeHandleGuard] 守卫，close 与 process/setter
 * 真互斥（不会 destroy 后还有在途 JNI 拿悬空指针）；忘 close 时有兜底回收。
 *
 * 缓冲区契约：direct + 小端；从各自 position 起处理 [lengthBytes] 字节，
 * length 必须是整帧（channels×2 字节）且不超过两边 remaining，
 * 否则返回 0 不进 JNI。position/limit 不会被推进。
 */
class NativeEq31(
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
     * 31 段增益（dB）。统一语义：空数组 = 全 0dB 清零（与会话侧一致）；
     * 不足 31 按 0dB 补齐，超过截断；非有限段回退 0dB。
     * @return true = 已下发
     */
    fun setGains31(gainsDb: FloatArray): Boolean {
        val sanitized = NativeValidate.sanitizeGains31(gainsDb)
        return guard.withHandle { nativeSetGains31(it, sanitized) } != null
    }

    /** 段数：10 / 31 / 0（关）；其它值拒绝并保留旧设置 */
    fun setBands(bands: Int): Boolean {
        if (bands != 0 && bands != 10 && bands != 31) return false
        return guard.withHandle { nativeSetBands(it, bands) } != null
    }

    fun setEnabled(enabled: Boolean): Boolean =
        guard.withHandle { nativeSetEnabled(it, enabled) } != null

    fun setHeadroom(enabled: Boolean): Boolean =
        guard.withHandle { nativeSetHeadroom(it, enabled) } != null

    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /**
     * 处理一块交错 PCM16（in/out 可以是同一块）。
     *
     * 返回 0 表示"这条路不可用"（so 未加载 / 非 direct / 大端 / 长度非法 /
     * 会话没建起来），调用方必须回退，不能当作处理成功。
     */
    fun process(input: ByteBuffer, output: ByteBuffer, lengthBytes: Int): Int {
        val frameBytes = channels * 2
        if (lengthBytes <= 0 || frameBytes <= 0 || lengthBytes % frameBytes != 0) return 0
        if (!NativeValidate.isUsableBuffer(input, writable = false) ||
            !NativeValidate.isUsableBuffer(output, writable = true)
        ) {
            return 0
        }
        if (lengthBytes > input.remaining() || lengthBytes > output.remaining()) return 0
        val inWindow = NativeValidate.windowBuffer(input, lengthBytes)
        val outWindow = NativeValidate.windowBuffer(output, lengthBytes)
        return guard.withHandle { nativeProcess(it, inWindow, outWindow, lengthBytes) } ?: 0
    }

    override fun close() {
        guard.close()
    }

    private external fun nativeCreate(sampleRate: Int, channels: Int): Long
    private external fun nativeSetGains31(handle: Long, gainsDb: FloatArray)
    private external fun nativeSetBands(handle: Long, bands: Int)
    private external fun nativeSetEnabled(handle: Long, enabled: Boolean)
    private external fun nativeSetHeadroom(handle: Long, enabled: Boolean)
    private external fun nativeReset(handle: Long)
    private external fun nativeProcess(
        handle: Long,
        input: ByteBuffer,
        output: ByteBuffer,
        lengthBytes: Int,
    ): Int

    companion object {
        // @JvmStatic 让方法落在 NativeEq31 类上，JNI 符号与原实例方法一致；
        // 同时 destroy 引用不捕获实例，兜底回收才能真正触发
        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
