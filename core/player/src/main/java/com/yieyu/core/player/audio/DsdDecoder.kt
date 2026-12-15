package com.yieyu.core.player.audio

import com.yieyu.core.domain.util.asBit

import kotlin.math.roundToInt

/** DSD→PCM 流式解码：1-bit sigma-delta 低通抽取到 176.4kHz PCM16。 */
class DsdPcmDecoder(
    private val info: DsdStreamInfo,
    /** 输出声道：多声道源只取前两声道（FL/FR），界面如实标注 */
    val outputChannels: Int = minOf(2, info.channelCount),
) {
    private val decimation = info.decimation
    private val bytesPerFrame = decimation / 8

    /** FIR 窗口字节数：抽头数 4(R-1)+1 bit，向上取整到字节 */
    private val windowBytes = (4 * (decimation - 1) + 1 + 7) / 8

    /** 查表：lut[距最新字节的距离][字节值] = 该字节对输出的贡献（已归一化+电平对齐） */
    private val lut: Array<FloatArray> = buildLut()

    /** 每声道历史窗口（环形，[historyPos] 指向该声道最新字节的下一格） */
    private val history: Array<ByteArray> =
        Array(outputChannels) { ByteArray(windowBytes) { SILENCE_BYTE } }
    private val historyPos = IntArray(outputChannels)

    /** 不足一帧的尾字节（每声道各一份，长度恒 < bytesPerFrame） */
    private val pending: Array<ByteArray> =
        Array(outputChannels) { ByteArray(bytesPerFrame) }
    private var pendingLength = 0

    /** 补偿 FIR 状态：每声道 47 抽头环形延迟线 */
    private val firState: Array<FloatArray> =
        Array(outputChannels) { FloatArray(COMPENSATION_FIR.size) }
    private var firPos = 0

    /** 复用输出缓冲（交织 PCM16），[process] 返回有效帧数 */
    var output: ShortArray = ShortArray(0)
        private set

    init {
        require(decimation >= 8 && decimation % 8 == 0) {
            "抽取比 $decimation 不是 8 的倍数，无法字节对齐解码"
        }
        require(outputChannels in 1..2) { "输出声道只能是 1 或 2" }
    }

    fun reset() {
        for (channel in history) channel.fill(SILENCE_BYTE)
        historyPos.fill(0)
        pendingLength = 0
        for (channel in firState) channel.fill(0f)
        firPos = 0
    }

    /** 解码一块。[channelBytes] 至少 [outputChannels] 段，
     * 每段从[offset] 起 [length] 字节（各声道等长）。 */
    fun process(
        channelBytes: Array<ByteArray>,
        offset: Int,
        length: Int,
    ): Int {
        val totalBytes = pendingLength + length
        val frames = totalBytes / bytesPerFrame
        frames.takeIf { it == 0 }?.let {
            // 整块都不够一帧：拼进 pending 等下一块
            for (ch in 0 until outputChannels) {
                channelBytes[ch].copyInto(
                    pending[ch],
                    pendingLength,
                    offset,
                    offset + length,
                )
            }
            pendingLength = totalBytes
            return 0
        }
        ensureOutput(frames)
        var consumedFromInput = 0
        var frameIndex = 0
        // 先把 pending 拼满第一帧（如果有）
        pendingLength.takeIf { it > 0 }?.let { pendingBytes ->
            val need = bytesPerFrame - pendingBytes
            for (ch in 0 until outputChannels) {
                channelBytes[ch].copyInto(
                    pending[ch],
                    pendingBytes,
                    offset,
                    offset + need,
                )
            }
            decodeFrame(pending, 0, frameIndex++)
            consumedFromInput = need
            pendingLength = 0
        }
        val remainingFrames = frames - frameIndex
        for (f in 0 until remainingFrames) {
            decodeFrame(
                channelBytes,
                offset + consumedFromInput + f * bytesPerFrame,
                frameIndex++,
            )
        }
        val leftover = length - consumedFromInput - remainingFrames * bytesPerFrame
        leftover.takeIf { it > 0 }?.let { tail ->
            for (ch in 0 until outputChannels) {
                channelBytes[ch].copyInto(
                    pending[ch],
                    0,
                    offset + length - tail,
                    offset + length,
                )
            }
            pendingLength = tail
        }
        return frames
    }

    /** 解一帧：新字节进历史窗口 → 查表求和 → 补偿 FIR → 钳位写出 */
    private fun decodeFrame(
        channelBytes: Array<ByteArray>,
        offset: Int,
        frameIndex: Int,
    ) {
        for (ch in 0 until outputChannels) {
            val window = history[ch]
            val source = channelBytes[ch]
            var pos = historyPos[ch]
            for (b in 0 until bytesPerFrame) {
                window[pos] = source[offset + b]
                pos = (pos + 1) % windowBytes
            }
            historyPos[ch] = pos
            // pos 指向最旧字节；距最新距离 d 的字节在 (pos - 1 - d) mod windowBytes
            var sum = 0f
            for (distance in 0 until windowBytes) {
                val index = (pos - 1 - distance).mod(windowBytes)
                sum += lut[distance][window[index].toInt() and 0xFF]
            }
            output[frameIndex * outputChannels + ch] =
                compensate(ch, sum).toPcm16()
        }
    }

    /** 对称 FIR：只算一半乘法，延迟线环形推进 */
    private fun compensate(channel: Int, input: Float): Float {
        val state = firState[channel]
        val taps = COMPENSATION_FIR.size
        state[firPos] = input
        var sum = 0f
        val half = taps / 2
        for (i in 0 until half) {
            val a = (firPos - i).mod(taps)
            val b = (firPos - (taps - 1 - i)).mod(taps)
            sum += COMPENSATION_FIR[i] * (state[a] + state[b])
        }
        val center = (firPos - half).mod(taps)
        sum += COMPENSATION_FIR[half] * state[center]
        firPos = (firPos + (channel == outputChannels - 1).asBit()) % taps
        return sum
    }

    private fun ensureOutput(frames: Int) {
        val needed = frames * outputChannels
        output = output.takeIf { it.size >= needed } ?: ShortArray(needed)
    }

    private fun Float.toPcm16(): Short {
        val clamped = when {
            isNaN() -> 0f
            this > 1f -> 1f
            this < -1f -> -1f
            else -> this
        }
        return (clamped * 32767f).roundToInt()
            .coerceIn(-32768, 32767).toShort()
    }

    /** 建查表：CIC 等价 FIR 系数 h[0..4(R-1)]（h[0] 对应最新 bit），距最新 d 字节的字节内，
     * MSB 是该字节最早的 bit（距最新 8d+7）， LSB 是最新（距最新 8d）。 */
    private fun buildLut(): Array<FloatArray> {
        val taps = 4 * (decimation - 1) + 1
        // 矩形窗自卷积 4 次（Double 累积防大 R 时精度丢）
        var coeffs = DoubleArray(1) { 1.0 }
        repeat(4) {
            val next = DoubleArray(coeffs.size + decimation - 1)
            for (i in coeffs.indices) {
                for (j in 0 until decimation) {
                    next[i + j] += coeffs[i]
                }
            }
            coeffs = next
        }
        check(coeffs.size == taps)
        val norm = LEVEL_GAIN / Math.pow(decimation.toDouble(), 4.0)
        return Array(windowBytes) { distance ->
            FloatArray(256) { byteValue ->
                var sum = 0.0
                // bit 循环 0 对应 MSB（该字节最早的 bit，距最新 8d+7），循环 7 对应 LSB（最新，距最新 8d）；
                // 写反会把字节内 8 个 bit 的时间顺序倒置，过零附近抖出假过零
                // 系数对称：coeffs[age] 与 coeffs[taps-1-age] 相等，
                // age 从最新数起直接用 coeffs[age] 即可（对称性保证）
                for (bit in (0 until 8).filter { distance * 8 + (7 - it) < taps }) {
                    val age = distance * 8 + (7 - bit)
                    val isOne = (byteValue shr (7 - bit)) and 1 == 1
                    sum += coeffs[age] * listOf(-1, 1)[isOne.asBit()]
                }
                (sum * norm).toFloat()
            }
        }
    }

    companion object {
        /** DSD 静音图样字节（10101010，密度 0.5 → 输出近零） */
        const val SILENCE_BYTE: Byte = 0xAA.toByte()

        /** 电平对齐：DSD 0dB = 50% 调制深度，+6dB 对齐 PCM 等效电平 */
        const val LEVEL_GAIN = 2.0

        /** 下垂补偿 + 超声低通 FIR（47 抽头对称，176.4kHz）。离线设计目标：
         * 1/CIC(f)（f≤20kHz）→ 44kHz 余弦滚降到零， Hann 窗、DC 归一化。总响应 20kHz 内 ±0.15dB。 */
        val COMPENSATION_FIR = floatArrayOf(
            0.0f, -1.0e-8f, -9.82e-6f, -1.251e-5f, 1.396e-5f, -1.179e-5f,
            -7.763e-5f, 0.00010542f, 0.000463f, 0.00019955f, -0.0006758f,
            -0.00059104f, 0.00039017f, -0.00095266f, -0.00391073f,
            0.00076929f, 0.01560283f, 0.01796642f, -0.01807903f,
            -0.06660561f, -0.04370498f, 0.10266526f, 0.29998808f,
            0.39293524f, 0.29998808f, 0.10266526f, -0.04370498f,
            -0.06660561f, -0.01807903f, 0.01796642f, 0.01560283f,
            0.00076929f, -0.00391073f, -0.00095266f, 0.00039017f,
            -0.00059104f, -0.0006758f, 0.00019955f, 0.000463f,
            0.00010542f, -7.763e-5f, -1.179e-5f, 1.396e-5f, -1.251e-5f,
            -9.82e-6f, -1.0e-8f, 0.0f,
        )
    }
}

/** DSD 位序工具：LSB-first（DSF bitsPerSample=1）逐字节位反转成 MSB-first */
object DsdBits {
    private val REVERSE_TABLE = ByteArray(256) { value ->
        var v = value
        var r = 0
        repeat(8) {
            r = (r shl 1) or (v and 1)
            v = v shr 1
        }
        r.toByte()
    }

    fun reverseByte(value: Byte): Byte = REVERSE_TABLE[value.toInt() and 0xFF]

    /** 原地反转 [bytes] 的 [offset, offset+length) 段 */
    fun reverseInPlace(bytes: ByteArray, offset: Int, length: Int) {
        for (i in offset until offset + length) {
            bytes[i] = REVERSE_TABLE[bytes[i].toInt() and 0xFF]
        }
    }
}

/** DoP（DSD over PCM）打包：每声道每帧 2 字节 DSD 装进一个 24bit PCM 样本，
 * 最高字节放交替标记 0x05/0xFA，DAC 靠标记识别并还原 DSD。 */
class DopPacker(private val channelCount: Int) {

    private var markerIs05 = true
    private val pending = ByteArray(channelCount)
    private var hasPending = false

    /** 复用输出缓冲，[process] 返回有效字节数 */
    var output: ByteArray = ByteArray(0)
        private set

    init {
        require(channelCount in 1..2) { "DoP 只支持单/双声道" }
    }

    fun reset() {
        markerIs05 = true
        hasPending = false
    }

    /** 打包一块。[channelBytes] 每声道从 [offset] 起 [length] 字节等长。返回产出
     * 字节数（帧数 × 声道 × 3）。 */
    fun process(
        channelBytes: Array<ByteArray>,
        offset: Int,
        length: Int,
    ): Int {
        val totalPerChannel = length + hasPending.asBit()
        val frames = totalPerChannel / 2
        frames.takeIf { it == 0 }?.let {
            length.takeIf { it == 1 }?.let {
                for (ch in 0 until channelCount) {
                    pending[ch] = channelBytes[ch][offset]
                }
                hasPending = true
            }
            return 0
        }
        val needed = frames * channelCount * 3
        output = output.takeIf { it.size >= needed } ?: ByteArray(needed)
        var outPos = 0
        var consumed = 0
        hasPending.takeIf { it }?.let {
            outPos = writeFrame(output, outPos) { ch ->
                pending[ch] to channelBytes[ch][offset]
            }
            consumed = 1
            hasPending = false
        }
        val remainingFrames = frames - consumed.coerceAtMost(1)
        for (f in 0 until remainingFrames) {
            val base = offset + consumed + f * 2
            outPos = writeFrame(output, outPos) { ch ->
                channelBytes[ch][base] to channelBytes[ch][base + 1]
            }
        }
        val leftover = length - consumed - remainingFrames * 2
        leftover.takeIf { it == 1 }?.let {
            for (ch in 0 until channelCount) {
                pending[ch] = channelBytes[ch][offset + length - 1]
            }
            hasPending = true
        }
        return outPos
    }

    /** 流尾冲刷：剩一个奇数字节时补 DSD 静音图样凑满最后一帧 */
    fun flush(): Int {
        hasPending.takeIf { it } ?: return 0
        hasPending = false
        output = output.takeIf { it.size >= channelCount * 3 }
            ?: ByteArray(channelCount * 3)
        return writeFrame(output, 0) { ch -> pending[ch] to IDLE_BYTE }
    }

    private inline fun writeFrame(
        out: ByteArray,
        startPos: Int,
        bytesFor: (Int) -> Pair<Byte, Byte>,
    ): Int {
        val marker = listOf(MARKER_FA, MARKER_05)[markerIs05.asBit()]
        markerIs05 = !markerIs05
        var pos = startPos
        for (ch in 0 until channelCount) {
            val (first, second) = bytesFor(ch)
            out[pos++] = second
            out[pos++] = first
            out[pos++] = marker
        }
        return pos
    }

    companion object {
        const val MARKER_05: Byte = 0x05
        const val MARKER_FA: Byte = 0xFA.toByte()

        /** DSD 空闲/静音图样（01101001，密度 0.5） */
        const val IDLE_BYTE: Byte = 0x69
    }
}
