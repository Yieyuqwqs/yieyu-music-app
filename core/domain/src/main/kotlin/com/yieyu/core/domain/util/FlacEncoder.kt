package com.yieyu.core.domain.util

import java.io.OutputStream
import kotlin.math.floor
import kotlin.math.log2

/**
 * 纯 Kotlin FLAC 编码器（录音机用）：固定预测器（0–4 阶自选）+
 * Rice 编码，逐帧独立、流式写入，内存只占一个块。
 *
 * 为什么自研：Android 系统没有保证可用的 FLAC 编码器入口
 * （MediaCodec 的 audio/flac 编码器机型覆盖不全、容器组装无文档），
 * 拿不准的路径会产出播不了的文件。FLAC 格式本身是公开规范，
 * 固定预测子集实现可控且可单测（CRC/帧头/残差编码都有向量钉住）。
 *
 * 取舍如实：没有 LPC 与声道间预测，压缩率不如专业编码器
 * （语音/音乐约 WAV 的 45–70%），但逐样本无损、任何播放器可解。
 * 静音/恒定块走 constant 子帧，噪声类不可压块自动退 verbatim，
 * 保证最坏体积也只比 WAV 大帧头开销。
 *
 * 只支持 16bit、1–2 声道（录音机规格）；采样率任意正值。
 */
class FlacEncoder(
    private val output: OutputStream,
    private val sampleRate: Int,
    private val channels: Int,
) {
    init {
        require(sampleRate > 0) { "采样率必须为正" }
        require(channels in 1..2) { "只支持单/双声道" }
    }

    /** 已编码的每声道样本数（= 帧数），停止时回填 STREAMINFO 用 */
    var totalSamples: Long = 0L
        private set

    private var frameNumber = 0
    private var headerWritten = false

    // 当前块的交织样本缓冲，攒满 BLOCK_SIZE 帧写一帧
    private val block = ShortArray(BLOCK_SIZE * channels)
    private var blockFrames = 0

    /** 写文件头（fLaC + STREAMINFO，总样本先写 0，[patchTotalSamples] 回填） */
    fun writeHeader() {
        check(!headerWritten) { "文件头只能写一次" }
        headerWritten = true
        val streamInfo = ByteArray(STREAMINFO_SIZE)
        // min/max blocksize：尾帧不足一块时更小，min 写规范下限 16
        putU16(streamInfo, 0, 16)
        putU16(streamInfo, 2, BLOCK_SIZE)
        // min/max framesize 0 = 未知；随后 20bit 采样率/3bit 声道-1/5bit 位深-1/36bit 总样本
        val packed = (sampleRate.toLong() shl 44) or
            ((channels - 1).toLong() shl 41) or
            ((BITS_PER_SAMPLE - 1).toLong() shl 36)
        for (i in 0 until 8) {
            streamInfo[10 + i] = (packed ushr (56 - 8 * i)).toByte()
        }
        // MD5 全 0 = 未设置（规范允许，解码器跳过校验）
        output.write(byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte()))
        output.write(0x80) // 最后一块 metadata + 类型 0（STREAMINFO）
        output.write(0)
        output.write(0)
        output.write(STREAMINFO_SIZE)
        output.write(streamInfo)
    }

    /** 喂交织 PCM16 样本（frames 帧）；攒满一块自动写帧 */
    fun writeSamples(interleaved: ShortArray, frames: Int) {
        check(headerWritten) { "先写文件头" }
        var offset = 0
        var remaining = frames
        while (remaining > 0) {
            val take = minOf(remaining, BLOCK_SIZE - blockFrames)
            interleaved.copyInto(
                block,
                blockFrames * channels,
                offset * channels,
                (offset + take) * channels,
            )
            blockFrames += take
            offset += take
            remaining -= take
            if (blockFrames == BLOCK_SIZE) flushBlock()
        }
    }

    /** 收尾：把不足一块的尾巴写成最后一帧（可小于 BLOCK_SIZE） */
    fun finish() {
        if (blockFrames > 0) flushBlock()
        output.flush()
    }

    private fun flushBlock() {
        val frames = blockFrames
        blockFrames = 0
        if (frames == 0) return
        val frame = encodeFrame(block, frames, channels, frameNumber)
        output.write(frame)
        frameNumber++
        totalSamples += frames
    }

    companion object {
        const val BLOCK_SIZE = 4096
        const val BITS_PER_SAMPLE = 16
        const val STREAMINFO_SIZE = 34

        /** STREAMINFO 里总样本字段的文件偏移（回填用） */
        const val TOTAL_SAMPLES_OFFSET = 4 + 4 + 10

        /**
         * 把 [totalSamples] 回填进已写好的文件头字节区（36bit 字段，
         * 与采样率/声道/位深共用 8 字节打包区，只改低 36 位）。
         * 调用方用 RandomAccessFile 读出该 8 字节、改完写回。
         */
        fun patchPackedField(packed: ByteArray, totalSamples: Long): ByteArray {
            require(packed.size == 8)
            var value = 0L
            for (byte in packed) value = (value shl 8) or (byte.toLong() and 0xFF)
            // 保留高 28 位（采样率/声道/位深），只换低 36 位总样本。
            // 注意不能写 (0xFFFF_FFFFL shl 36).inv()：32 位全 1 左移 36
            // 溢出后取反恰好只剩低 36 位，会把采样率等字段清零。
            value = (value and (-1L shl 36)) or
                (totalSamples and ((1L shl 36) - 1))
            return ByteArray(8) { i -> (value ushr (56 - 8 * i)).toByte() }
        }

        /** 编一帧（纯函数，单测向量钉住帧头/CRC/子帧选择） */
        internal fun encodeFrame(
            interleaved: ShortArray,
            frames: Int,
            channels: Int,
            frameNumber: Int,
        ): ByteArray {
            val header = FrameHeader(frames, channels, frameNumber)
            val writer = BitWriter()
            for (channel in 0 until channels) {
                val samples = IntArray(frames) { i ->
                    interleaved[i * channels + channel].toInt()
                }
                writeSubframe(writer, samples)
            }
            writer.alignToByte()
            val frame = header.bytes + writer.toByteArray()
            val crc = crc16(frame)
            return frame + byteArrayOf((crc ushr 8).toByte(), crc.toByte())
        }

        private class FrameHeader(frames: Int, channels: Int, frameNumber: Int) {
            val bytes: ByteArray

            init {
                val out = mutableListOf<Byte>()
                // 同步码 14bit + 保留 1bit + 固定块长策略 0
                out += 0xFF.toByte()
                out += 0xF8.toByte()
                // 块长码：4096 = 256*2^4 → 码 12；其它块长走 16bit 显式（码 7）
                val blockCode = if (frames == BLOCK_SIZE) 12 else 7
                out += (blockCode shl 4).toByte() // 采样率码 0 = 取 STREAMINFO
                // 声道分配（独立声道 = 声道数-1）/ 位深码 4 = 16bit / 保留 0
                out += (((channels - 1) shl 4) or (4 shl 1)).toByte()
                out += codedNumber(frameNumber).toList()
                if (blockCode == 7) {
                    out += ((frames - 1) ushr 8).toByte()
                    out += (frames - 1).toByte()
                }
                val headerBytes = out.toByteArray()
                bytes = headerBytes + crc8(headerBytes).toByte()
            }
        }

        /** FLAC 的 UTF-8 式变长编码数（帧号） */
        internal fun codedNumber(value: Int): ByteArray {
            require(value >= 0)
            if (value < 0x80) return byteArrayOf(value.toByte())
            for (extra in 1..6) {
                val capacityBits = if (extra < 6) 6 + 5 * extra else 31
                if (value < (1 shl capacityBits)) {
                    val firstBits = capacityBits - 6 * extra
                    val firstValue = (value ushr (6 * extra)) and ((1 shl firstBits) - 1)
                    val lead = (0xFF shl (8 - (extra + 1))) and 0xFF
                    val out = ByteArray(extra + 1)
                    out[0] = (lead or firstValue).toByte()
                    for (i in extra - 1 downTo 0) {
                        out[extra - i] = (0x80 or ((value ushr (6 * i)) and 0x3F)).toByte()
                    }
                    return out
                }
            }
            throw IllegalArgumentException("帧号过大：$value")
        }

        private val FIXED_COEFFICIENTS = arrayOf(
            intArrayOf(),
            intArrayOf(1),
            intArrayOf(2, -1),
            intArrayOf(3, -3, 1),
            intArrayOf(4, -6, 4, -1),
        )

        private fun writeSubframe(writer: BitWriter, samples: IntArray) {
            // constant 子帧：整块同值（静音最常见）只写一个样本
            if (samples.all { it == samples[0] }) {
                writer.write(0, 1) // 填充位
                writer.write(0b000000, 6) // constant
                writer.write(0, 1) // 无 wasted bits
                writer.writeSigned(samples[0], BITS_PER_SAMPLE)
                return
            }
            // 选残差编码代价最小的固定预测阶数
            var bestOrder = 0
            var bestResiduals: IntArray? = null
            var bestParam = 0
            var bestCost = Long.MAX_VALUE
            for (order in 0..4) {
                if (samples.size <= order) continue
                val residuals = residuals(samples, order)
                val param = riceParameter(residuals)
                var cost = order.toLong() * BITS_PER_SAMPLE
                for (residual in residuals) {
                    val unsigned = zigzag(residual)
                    cost += (unsigned ushr param) + 1L + param
                }
                if (cost < bestCost) {
                    bestCost = cost
                    bestOrder = order
                    bestResiduals = residuals
                    bestParam = param
                }
            }
            val residuals = bestResiduals
            // 不可压（白噪声）：verbatim 逐样本写，保证体积不膨胀
            if (residuals == null ||
                bestCost + 16 >= samples.size.toLong() * BITS_PER_SAMPLE
            ) {
                writer.write(0, 1)
                writer.write(0b000001, 6) // verbatim
                writer.write(0, 1)
                for (sample in samples) writer.writeSigned(sample, BITS_PER_SAMPLE)
                return
            }
            writer.write(0, 1)
            writer.write(0b001000 or bestOrder, 6) // 固定预测器，低 3 位阶数
            writer.write(0, 1)
            for (i in 0 until bestOrder) {
                writer.writeSigned(samples[i], BITS_PER_SAMPLE)
            }
            writer.write(0, 2) // 残差编码：Rice 4bit 参数
            writer.write(0, 4) // 分区阶数 0（整块一个分区）
            writer.write(bestParam, 4)
            for (residual in residuals) {
                val unsigned = zigzag(residual)
                writer.writeUnary(unsigned ushr bestParam)
                if (bestParam > 0) {
                    writer.write(unsigned and ((1 shl bestParam) - 1), bestParam)
                }
            }
        }

        internal fun residuals(samples: IntArray, order: Int): IntArray {
            val coefficients = FIXED_COEFFICIENTS[order]
            return IntArray(samples.size - order) { index ->
                val i = index + order
                var predicted = 0
                for (j in 0 until order) {
                    predicted += coefficients[j] * samples[i - 1 - j]
                }
                samples[i] - predicted
            }
        }

        /** Rice 参数：按残差 zigzag 均值取 log2，钳 0..14（15 是逃逸码，不能用） */
        internal fun riceParameter(residuals: IntArray): Int {
            if (residuals.isEmpty()) return 0
            var sum = 0L
            for (residual in residuals) sum += zigzag(residual)
            val mean = sum.toDouble() / residuals.size
            if (mean < 1.0) return 0
            return floor(log2(mean)).toInt().coerceIn(0, 14)
        }

        /** 有符号 → 无符号 zigzag（FLAC 残差映射） */
        internal fun zigzag(value: Int): Int = (value shl 1) xor (value shr 31)

        internal fun crc8(bytes: ByteArray): Int {
            var crc = 0
            for (byte in bytes) {
                crc = crc xor (byte.toInt() and 0xFF)
                repeat(8) {
                    crc = if (crc and 0x80 != 0) {
                        ((crc shl 1) xor 0x07) and 0xFF
                    } else {
                        (crc shl 1) and 0xFF
                    }
                }
            }
            return crc
        }

        internal fun crc16(bytes: ByteArray): Int {
            var crc = 0
            for (byte in bytes) {
                crc = crc xor ((byte.toInt() and 0xFF) shl 8)
                repeat(8) {
                    crc = if (crc and 0x8000 != 0) {
                        ((crc shl 1) xor 0x8005) and 0xFFFF
                    } else {
                        (crc shl 1) and 0xFFFF
                    }
                }
            }
            return crc
        }

        private fun putU16(target: ByteArray, offset: Int, value: Int) {
            target[offset] = (value ushr 8).toByte()
            target[offset + 1] = value.toByte()
        }
    }

    /** MSB 优先位写入器（FLAC 全格式大端位序） */
    internal class BitWriter {
        private var bytes = ByteArray(1024)
        private var size = 0
        private var accumulator = 0
        private var bits = 0

        fun write(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                accumulator = (accumulator shl 1) or ((value ushr i) and 1)
                bits++
                if (bits == 8) {
                    ensure(size + 1)
                    bytes[size++] = accumulator.toByte()
                    accumulator = 0
                    bits = 0
                }
            }
        }

        fun writeSigned(value: Int, count: Int) =
            write(value and ((1 shl count) - 1), count)

        fun writeUnary(quotient: Int) {
            repeat(quotient) { write(0, 1) }
            write(1, 1)
        }

        fun alignToByte() {
            if (bits > 0) write(0, 8 - bits)
        }

        fun toByteArray(): ByteArray = bytes.copyOf(size)

        private fun ensure(capacity: Int) {
            if (capacity > bytes.size) {
                bytes = bytes.copyOf(maxOf(capacity, bytes.size * 2))
            }
        }
    }
}
