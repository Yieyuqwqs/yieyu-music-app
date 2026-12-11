package com.yieyu.core.domain.util

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FLAC 编码器向量测试。帧字节向量由独立原型实现产出并经 ffmpeg
 * 解码逐样本验证（正弦/噪声/静音/单双声道/奇数长），这里钉住
 * Kotlin 实现与原型逐字节一致，防移植漂移。
 */
class FlacEncoderTest {

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { i ->
            text.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }

    private fun encodeAll(
        interleaved: ShortArray,
        channels: Int,
        sampleRate: Int = 48_000,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val encoder = FlacEncoder(out, sampleRate, channels)
        encoder.writeHeader()
        encoder.writeSamples(interleaved, interleaved.size / channels)
        encoder.finish()
        val bytes = out.toByteArray()
        // 模拟录完回填总样本数
        val packed = bytes.copyOfRange(
            FlacEncoder.TOTAL_SAMPLES_OFFSET,
            FlacEncoder.TOTAL_SAMPLES_OFFSET + 8,
        )
        FlacEncoder.patchPackedField(packed, encoder.totalSamples)
            .copyInto(bytes, FlacEncoder.TOTAL_SAMPLES_OFFSET)
        return bytes
    }

    @Test
    fun monoFrame_matchesVerifiedVector() {
        val samples = shortArrayOf(0, 1000, 2000, 3000, 2000, 1000, 0, -1000)
        val bytes = encodeAll(samples, channels = 1)
        // 文件头：fLaC + STREAMINFO 块头
        assertEquals("fLaC", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals(0x80.toByte(), bytes[4])
        assertEquals(34, bytes[7].toInt())
        // 帧字节与原型逐字节一致（固定预测 + Rice + CRC8/16）
        val frame = bytes.copyOfRange(42, bytes.size)
        assertArrayEquals(
            hex("fff870080000070f14000003e802600800073f0040100094aa"),
            frame,
        )
    }

    @Test
    fun stereoConstant_matchesVerifiedVector() {
        val interleaved = ShortArray(20) { i -> if (i % 2 == 0) 0 else 500 }
        val bytes = encodeAll(interleaved, channels = 2)
        val frame = bytes.copyOfRange(42, bytes.size)
        // 双声道整块恒定（L=0/R=500）走 constant 子帧：每声道
        // 填充位+类型 000000+无 wasted+16bit 样本。此向量已用 ffmpeg
        // 解码逐样本验证（0,500 交织 ×10）。早期原型无 constant 子帧、
        // 用固定预测编码同一数据，向量与现实现不一致属原型过时，
        // 不是编码错误——两帧 ffmpeg 均逐样本解出相同 PCM。
        assertArrayEquals(
            hex("fff87018000009420000000001f490c6"),
            frame,
        )
    }

    @Test
    fun duration_readableFromPatchedHeader() {
        // 48000 帧单声道 = 1 秒
        val bytes = encodeAll(ShortArray(48_000) { (it % 100).toShort() }, channels = 1)
        assertEquals(1000L, RecorderAudio.flacDurationMs(bytes))
    }

    @Test
    fun streamingBlocks_splitAtBlockSize() {
        // 4096+10 帧应产出两帧，第二帧块长显式编码
        val out = ByteArrayOutputStream()
        val encoder = FlacEncoder(out, 48_000, 1)
        encoder.writeHeader()
        encoder.writeSamples(ShortArray(4096) { 100 }, 4096)
        val afterFirst = out.size()
        encoder.writeSamples(ShortArray(10) { 100 }, 10)
        // 不足一块不写帧，finish 才落尾帧
        assertEquals(afterFirst, out.size())
        encoder.finish()
        assertTrue(out.size() > afterFirst)
        assertEquals(4106L, encoder.totalSamples)
    }

    @Test
    fun residuals_fixedPredictors() {
        val samples = intArrayOf(10, 20, 30, 40)
        assertArrayEquals(intArrayOf(10, 20, 30, 40), FlacEncoder.residuals(samples, 0))
        assertArrayEquals(intArrayOf(10, 10, 10), FlacEncoder.residuals(samples, 1))
        assertArrayEquals(intArrayOf(0, 0), FlacEncoder.residuals(samples, 2))
    }

    @Test
    fun riceParameter_andZigzag() {
        assertEquals(0, FlacEncoder.zigzag(0))
        assertEquals(1, FlacEncoder.zigzag(-1))
        assertEquals(2, FlacEncoder.zigzag(1))
        assertEquals(3, FlacEncoder.zigzag(-2))
        assertEquals(0, FlacEncoder.riceParameter(intArrayOf(0, 0, 0)))
        assertTrue(FlacEncoder.riceParameter(intArrayOf(10000, -10000)) in 10..14)
    }

    @Test
    fun codedNumber_utf8Style() {
        assertArrayEquals(byteArrayOf(0), FlacEncoder.codedNumber(0))
        assertArrayEquals(byteArrayOf(0x7F), FlacEncoder.codedNumber(0x7F))
        // 128 需要两字节：110xxxxx 10xxxxxx
        assertArrayEquals(
            byteArrayOf(0xC2.toByte(), 0x80.toByte()),
            FlacEncoder.codedNumber(128),
        )
    }

    @Test
    fun crc_knownValues() {
        assertEquals(0x5C, FlacEncoder.crc8(hex("fff8c04000")))
        // CRC16 对整帧校验：帧尾两字节应等于前面字节的 CRC
        val bytes = encodeAll(shortArrayOf(1, 2, 3, 4, 5), channels = 1)
        val frame = bytes.copyOfRange(42, bytes.size)
        val stored = ((frame[frame.size - 2].toInt() and 0xFF) shl 8) or
            (frame[frame.size - 1].toInt() and 0xFF)
        assertEquals(stored, FlacEncoder.crc16(frame.copyOf(frame.size - 2)))
    }
}
