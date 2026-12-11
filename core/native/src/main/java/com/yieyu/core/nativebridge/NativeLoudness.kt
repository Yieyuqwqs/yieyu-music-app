package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/**
 * EBU R128 / BS.1770 响度测量（纯 C++ 内核 `dsp/loudness.h`）。
 *
 * 只测量、不改样本：音频线程把（增益之前的）PCM16 喂进来，
 * 播放器/UI 线程周期性取 [snapshot]，据此慢速调整增益。
 *
 * 线程契约：
 * - [feed] 音频线程调用且须串行（单生产者）；零分配、零锁，
 *   只做 K-weighting 滤波 + 能量累积 + 真峰值插值；
 * - [snapshot] 任意非音频线程，可与 [feed] 并发；对数与两段门限
 *   计算都在 native 的这一侧完成；
 * - [reset] 任意线程（换歌/seek）：只置标志，下一次 [feed] 真正清状态，
 *   期间 [snapshot] 报空，不会把上一首的响度喂给增益控制；
 * - [close] 与上述入口由 [NativeHandleGuard] 真互斥，忘 close 有兜底回收。
 *
 * 降级契约：so 未加载 / 缺符号 / 参数非法时构造不抛异常，[isReady] 为
 * false，[feed] 返回 0、[snapshot] 返回 null，调用方据此停用响度均衡、
 * 回退原增益，绝不能把 0/null 当成"测得静音"。
 *
 * 缓冲区契约：direct + 小端；从 position 起读 [lengthBytes] 字节，
 * length 必须是整帧（channels×2 字节）且不超过 remaining，
 * 否则返回 0 不进 JNI。position/limit 不会被推进。
 */
class NativeLoudness(
    val sampleRate: Int,
    val channels: Int,
) : Closeable {

    /**
     * 一次测量快照。无信号/未喂满时对应响度为 [Double.NEGATIVE_INFINITY]
     * （不是 0）：[integratedLufs] 在喂满首个 400ms 块前恒为 -inf，
     * 在此之前增益决策应退回 [shortTermLufs] / [momentaryLufs]。
     */
    data class Snapshot(
        /** 400ms 滑窗 LUFS */
        val momentaryLufs: Double,
        /** 3s 滑窗 LUFS */
        val shortTermLufs: Double,
        /** 两段门限 Integrated LUFS（截至当前的门限响度，播完即全曲值） */
        val integratedLufs: Double,
        /** 4x 过采样真峰值 dBTP */
        val truePeakDbtp: Double,
        /** 样本峰值 dBFS */
        val samplePeakDbfs: Double,
        /** 已喂时长（秒） */
        val durationSeconds: Double,
        /** 已喂帧数 */
        val frames: Long,
        /** 计入 [integratedLufs] 的 400ms 块数 */
        val gatedBlocks: Long,
    )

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
     * 喂一块交错 PCM16（只测量）。音频线程零分配。
     * @return 实际消费的帧数；0 表示不可用/参数非法，调用方须停用测量
     */
    fun feed(input: ByteBuffer, lengthBytes: Int): Int {
        val frameBytes = channels * 2
        if (lengthBytes <= 0 || frameBytes <= 0 || lengthBytes % frameBytes != 0) return 0
        if (!NativeValidate.isUsableBuffer(input, writable = false)) return 0
        if (lengthBytes > input.remaining()) return 0
        val window = NativeValidate.windowBuffer(input, lengthBytes)
        return guard.withHandle { nativeFeed(it, window, lengthBytes, channels) } ?: 0
    }

    /** 请求清零（换歌/seek）；语义见类注释的线程契约 */
    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /**
     * 取快照（非音频线程，内部有两次小数组分配，别放热路径）。
     * @return null 表示不可用；可用但没喂过数据时返回全 -inf 的快照
     */
    fun snapshot(): Snapshot? {
        val doubles = DoubleArray(6)
        val longs = LongArray(2)
        val ok = guard.withHandle { nativeSnapshot(it, doubles, longs) } ?: return null
        if (!ok) return null
        return Snapshot(
            momentaryLufs = doubles[0],
            shortTermLufs = doubles[1],
            integratedLufs = doubles[2],
            truePeakDbtp = doubles[3],
            samplePeakDbfs = doubles[4],
            durationSeconds = doubles[5],
            frames = longs[0],
            gatedBlocks = longs[1],
        )
    }

    override fun close() {
        guard.close()
    }

    private external fun nativeCreate(sampleRate: Int, channels: Int): Long
    private external fun nativeReset(handle: Long)
    private external fun nativeFeed(
        handle: Long,
        input: ByteBuffer,
        lengthBytes: Int,
        channels: Int,
    ): Int
    private external fun nativeSnapshot(
        handle: Long,
        doubles: DoubleArray,
        longs: LongArray,
    ): Boolean

    companion object {
        // @JvmStatic 让 destroy 落在 NativeLoudness 类上，JNI 符号与实例方法一致；
        // 且引用不捕获实例，兜底回收才能真正触发（同 NativeEq31）
        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
