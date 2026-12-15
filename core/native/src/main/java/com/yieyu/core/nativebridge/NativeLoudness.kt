package com.yieyu.core.nativebridge

import java.io.Closeable
import java.nio.ByteBuffer

/** EBU R128 / BS.1770 响度测量（纯 C++ 内核 `dsp/loudness.h`）。 */
class NativeLoudness(
    val sampleRate: Int,
    val channels: Int,
) : Closeable {

    /** 一次测量快照。 */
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
        guard.installIf(
            NativeAudioBridge.isUsable &&
            NativeValidate.validRateChannels(sampleRate, channels),
        ) { nativeCreate(sampleRate, channels) }
        guard.registerForCleanup(this)
    }

    /** 喂一块交错 PCM16（只测量）。音频线程零分配。@return 实际消费的帧数；0 表示不可用/参数非法，调用方须停用测量；
     *  */
    fun feed(input: ByteBuffer, lengthBytes: Int): Int {
        val frameBytes = channels * 2
        return (lengthBytes > 0 && frameBytes > 0 && lengthBytes % frameBytes == 0 &&
            NativeValidate.isUsableBuffer(input, writable = false) &&
            lengthBytes <= input.remaining())
            .whenValid(0) {
                val window = NativeValidate.windowBuffer(input, lengthBytes)
                guard.withHandle { nativeFeed(it, window, lengthBytes, channels) } ?: 0
            }
    }

    /** 请求清零（换歌/seek）；语义见类注释的线程契约 */
    fun reset(): Boolean =
        guard.withHandle { nativeReset(it) } != null

    /** 取快照（非音频线程，内部有两次小数组分配，别放热路径）。@return null 表示不可用；
     * 可用但没喂过数据时返回全 -inf 的快照； */
    fun snapshot(): Snapshot? {
        val doubles = DoubleArray(6)
        val longs = LongArray(2)
        val ok = guard.withHandle { nativeSnapshot(it, doubles, longs) } == true
        return ok.takeIf { it }?.let {
            Snapshot(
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
        init { NativeBindTable.ensure() }
        // @JvmStatic 让 destroy 落在 NativeLoudness 类上，JNI 符号与实例方法一致；
        // 且引用不捕获实例，兜底回收才能真正触发（同 NativeEq31）
        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
