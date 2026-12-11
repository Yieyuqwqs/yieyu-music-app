package com.yieyu.core.player.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DSD→PCM 解码 host 验证：合成 1-bit sigma-delta 正弦调制向量，
 * 解码后幅度/频率合理；静音图样输出近零；分块喂与整块喂一致
 * （流式状态正确）；DoP 打包标记交替且载荷原样。
 */
class DsdDecoderTest {

    private fun info(
        sampleRate: Int = 2_822_400,
        channels: Int = 2,
    ) = DsdStreamInfo(
        container = DsdContainer.DSF,
        sampleRate = sampleRate,
        channelCount = channels,
        lsbFirst = false,
        dataOffset = 0L,
        dataLength = 0L,
        sampleCountPerChannel = 0L,
        blockSizePerChannel = 4096,
    )

    /**
     * 二阶误差反馈 1-bit 调制：密度 = 0.5 + depth·sin。
     * depth=0.25 即 DSD 0dB 参考（50% 调制深度），
     * 解码电平对齐后应还原为满幅 PCM 正弦。
     */
    private fun modulate(
        freqHz: Double,
        seconds: Double,
        dsdRate: Int = 2_822_400,
        depth: Double = 0.125,
    ): ByteArray {
        val bitCount = (seconds * dsdRate).toInt()
        val out = ByteArray(bitCount / 8)
        var e1 = 0.0
        var e2 = 0.0
        for (i in 0 until bitCount) {
            val x = depth * sin(2.0 * PI * freqHz * i / dsdRate)
            val v = x + 2.0 * e1 - e2
            val y = if (v >= 0) 0.5 else -0.5
            e2 = e1
            e1 = v - y
            if (y > 0) {
                out[i / 8] = (out[i / 8].toInt() or (1 shl (7 - i % 8))).toByte()
            }
        }
        return out
    }

    private fun decodeMono(
        bytes: ByteArray,
        sampleRate: Int = 2_822_400,
        chunkBytes: Int = bytes.size,
    ): ShortArray {
        val decoder = DsdPcmDecoder(info(sampleRate, channels = 1))
        val collected = mutableListOf<Short>()
        var offset = 0
        while (offset < bytes.size) {
            val length = minOf(chunkBytes, bytes.size - offset)
            val frames = decoder.process(arrayOf(bytes), offset, length)
            for (i in 0 until frames) collected += decoder.output[i]
            offset += length
        }
        return collected.toShortArray()
    }

    private fun rms(samples: ShortArray, from: Int): Double {
        var sum = 0.0
        for (i in from until samples.size) {
            val v = samples[i] / 32768.0
            sum += v * v
        }
        return sqrt(sum / (samples.size - from))
    }

    @Test
    fun sineDecodesToExpectedAmplitudeAndFrequency() {
        // depth=0.125（DSD -6dB）→ 电平对齐后 PCM 幅度 0.5，RMS=0.5/√2
        val bytes = modulate(freqHz = 1000.0, seconds = 0.2, depth = 0.125)
        val pcm = decodeMono(bytes)
        val expectedFrames = bytes.size * 8 / 16 // DSD64 抽取比 16
        assertEquals(expectedFrames, pcm.size)
        val measuredRms = rms(pcm, pcm.size / 2)
        val expectedRms = 0.5 / sqrt(2.0)
        assertTrue(
            "RMS 应接近 $expectedRms，实际 $measuredRms",
            abs(measuredRms - expectedRms) < expectedRms * 0.15,
        )
        // 频率：后半段过零计数估算
        var crossings = 0
        for (i in pcm.size / 2 until pcm.size - 1) {
            if (pcm[i] < 0 && pcm[i + 1] >= 0) crossings++
        }
        val seconds = (pcm.size - pcm.size / 2) / 176_400.0
        val estimatedHz = crossings / seconds
        assertTrue(
            "频率应接近 1000Hz，估算 $estimatedHz",
            abs(estimatedHz - 1000.0) < 60.0,
        )
    }

    @Test
    fun highFrequencySineNotRolledOff() {
        val bytes = modulate(freqHz = 10_000.0, seconds = 0.1, depth = 0.125)
        val pcm = decodeMono(bytes)
        val measuredRms = rms(pcm, pcm.size / 2)
        val expectedRms = 0.5 / sqrt(2.0)
        assertTrue(
            "10kHz RMS 应接近 $expectedRms（补偿滤波保通带），实际 $measuredRms",
            abs(measuredRms - expectedRms) < expectedRms * 0.2,
        )
    }

    @Test
    fun silencePatternsDecodeNearZero() {
        for (pattern in listOf(0xAA, 0x55, 0x69, 0x96)) {
            val bytes = ByteArray(20_000) { pattern.toByte() }
            val pcm = decodeMono(bytes)
            val maxAbs = (pcm.size / 2 until pcm.size)
                .maxOf { abs(pcm[it].toInt()) }
            assertTrue(
                "静音图样 ${pattern.toString(16)} 输出应近零，最大 $maxAbs",
                maxAbs < 64,
            )
        }
    }

    @Test
    fun fullDensityClampsToPcmRange() {
        val pcm = decodeMono(ByteArray(20_000) { 0xFF.toByte() })
        assertEquals(32767, pcm.last().toInt())
        val negative = decodeMono(ByteArray(20_000) { 0x00 })
        assertTrue(negative.last() < -30_000)
    }

    @Test
    fun chunkedFeedingMatchesWholeFeeding() {
        val bytes = modulate(freqHz = 440.0, seconds = 0.05)
        val whole = decodeMono(bytes)
        // 故意用不对齐的块大小喂（3 字节），pending 拼接必须无损
        val chunked = decodeMono(bytes, chunkBytes = 3)
        assertArrayEquals(whole, chunked)
    }

    @Test
    fun dsd128DecimatesTo176k() {
        val bytes = modulate(
            freqHz = 1000.0,
            seconds = 0.1,
            dsdRate = 5_644_800,
            depth = 0.125,
        )
        val pcm = decodeMono(bytes, sampleRate = 5_644_800)
        val expectedFrames = bytes.size * 8 / 32
        assertEquals(expectedFrames, pcm.size)
        val measuredRms = rms(pcm, pcm.size / 2)
        assertTrue(abs(measuredRms - 0.5 / sqrt(2.0)) < 0.08)
    }

    @Test
    fun stereoChannelsIndependent() {
        val left = modulate(freqHz = 1000.0, seconds = 0.05, depth = 0.125)
        val right = ByteArray(left.size) { 0xAA.toByte() }
        val decoder = DsdPcmDecoder(info(channels = 2))
        val frames = decoder.process(arrayOf(left, right), 0, left.size)
        var rightMax = 0
        var leftMax = 0
        for (f in frames / 2 until frames) {
            leftMax = maxOf(leftMax, abs(decoder.output[f * 2].toInt()))
            rightMax = maxOf(rightMax, abs(decoder.output[f * 2 + 1].toInt()))
        }
        assertTrue("左声道应有信号", leftMax > 8_000)
        assertTrue("右声道静音应近零，实际 $rightMax", rightMax < 64)
    }

    @Test
    fun bitReverseRoundTrip() {
        for (value in 0..255) {
            val reversed = DsdBits.reverseByte(value.toByte())
            assertEquals(value.toByte(), DsdBits.reverseByte(reversed))
        }
        assertEquals(0x80.toByte(), DsdBits.reverseByte(0x01))
        assertEquals(0xAA.toByte(), DsdBits.reverseByte(0x55))
    }

    @Test
    fun dopPackingMarkersAlternateAndPayloadIntact() {
        val packer = DopPacker(channelCount = 2)
        val left = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val right = byteArrayOf(0x55, 0x66, 0x77, 0x88.toByte())
        val byteCount = packer.process(arrayOf(left, right), 0, 4)
        assertEquals(2 * 2 * 3, byteCount)
        val out = packer.output
        // 帧0：标记 0x05，低字节=第二 DSD 字节，中字节=第一
        assertEquals(0x22.toByte(), out[0])
        assertEquals(0x11.toByte(), out[1])
        assertEquals(DopPacker.MARKER_05, out[2])
        assertEquals(0x66.toByte(), out[3])
        assertEquals(0x55.toByte(), out[4])
        assertEquals(DopPacker.MARKER_05, out[5])
        // 帧1：标记 0xFA
        assertEquals(0x44.toByte(), out[6])
        assertEquals(0x33.toByte(), out[7])
        assertEquals(DopPacker.MARKER_FA, out[8])
    }

    @Test
    fun dopOddByteCarriedAcrossChunksAndFlushPads() {
        val packer = DopPacker(channelCount = 1)
        val first = packer.process(arrayOf(byteArrayOf(0xAB.toByte())), 0, 1)
        assertEquals(0, first)
        val second = packer.process(arrayOf(byteArrayOf(0xCD.toByte())), 0, 1)
        assertEquals(3, second)
        assertEquals(0xCD.toByte(), packer.output[0])
        assertEquals(0xAB.toByte(), packer.output[1])
        assertEquals(DopPacker.MARKER_05, packer.output[2])
        // 再喂奇数字节后 flush：补静音图样，标记继续交替
        packer.process(arrayOf(byteArrayOf(0x12)), 0, 1)
        val flushed = packer.flush()
        assertEquals(3, flushed)
        assertEquals(DopPacker.IDLE_BYTE, packer.output[0])
        assertEquals(0x12.toByte(), packer.output[1])
        assertEquals(DopPacker.MARKER_FA, packer.output[2])
    }
}
