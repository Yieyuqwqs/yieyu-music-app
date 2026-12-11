package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EBU R128 响度测量的仪器测试：验证 C++ 内核 + C ABI + JNI 整条链路。
 *
 * 校准锚点：立体声 1kHz 正弦、峰值 -20dBFS 时
 *   LUFS = -0.691 + 10log10(2 * (0.1^2/2) * |H_K(1kHz)|^2)
 *        = -0.691 - 20 + 0.70 ≈ -19.99
 * （-0.691 是 BS.1770 校准常数，+0.70dB 是 K-weighting 在 1kHz 的增益。）
 */
class NativeLoudnessTest {

    private val sampleRate = 48_000
    private val channels = 2

    private fun directBuffer(bytes: ByteArray): ByteBuffer =
        ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(bytes)
            flip()
        }

    /** 交错 PCM16 正弦；[fadeInSeconds] 淡入避免突发起始的插值过冲污染真峰值 */
    private fun toneBytes(
        seconds: Double,
        freq: Double,
        peakDbfs: Double,
        channelCount: Int = channels,
        phase: Double = 0.0,
        fadeInSeconds: Double = 0.0,
    ): ByteArray {
        val frames = (sampleRate * seconds).toInt()
        val amplitude = 10.0.pow(peakDbfs / 20.0)
        val shorts = ShortArray(frames * channelCount)
        for (frame in 0 until frames) {
            var value = amplitude * sin(2.0 * PI * freq * frame / sampleRate + phase)
            val fadeFrames = sampleRate * fadeInSeconds
            if (fadeFrames > 0 && frame < fadeFrames) value *= frame / fadeFrames
            val sample = (value * 32767.0).toInt().toShort()
            for (channel in 0 until channelCount) shorts[frame * channelCount + channel] = sample
        }
        val bytes = ByteArray(shorts.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)
        return bytes
    }

    /** 分块喂入（模拟音频回调的块大小），返回总消费帧数 */
    private fun feedAll(meter: NativeLoudness, bytes: ByteArray, chunkBytes: Int = 4096): Int {
        var offset = 0
        var frames = 0
        while (offset < bytes.size) {
            val length = minOf(chunkBytes, bytes.size - offset)
            val chunk = directBuffer(bytes.copyOfRange(offset, offset + length))
            frames += meter.feed(chunk, length)
            offset += length
        }
        return frames
    }

    @Test
    fun sessionIsReady() {
        val meter = NativeLoudness(sampleRate, channels)
        assertTrue("响度测量会话创建失败", meter.isReady)
        meter.close()
    }

    @Test
    fun stereoOneKilohertzMinus20_matchesBs1770Calibration() {
        val meter = NativeLoudness(sampleRate, channels)
        try {
            val frames = feedAll(meter, toneBytes(5.0, 1000.0, -20.0))
            assertEquals(5 * sampleRate, frames)
            val snap = meter.snapshot()!!
            assertEquals("momentary", -19.99, snap.momentaryLufs, 0.15)
            assertEquals("shortTerm", -19.99, snap.shortTermLufs, 0.15)
            assertEquals("integrated", -19.99, snap.integratedLufs, 0.2)
            assertEquals("truePeak", -20.0, snap.truePeakDbtp, 0.15)
            assertEquals("duration", 5.0, snap.durationSeconds, 0.01)
            assertTrue("应有门限块", snap.gatedBlocks > 0)
        } finally {
            meter.close()
        }
    }

    @Test
    fun silence_isNegativeInfinityNotZero() {
        val meter = NativeLoudness(sampleRate, channels)
        try {
            feedAll(meter, ByteArray(sampleRate * channels * 2 * 2))
            val snap = meter.snapshot()!!
            assertEquals(Double.NEGATIVE_INFINITY, snap.momentaryLufs, 0.0)
            assertEquals(Double.NEGATIVE_INFINITY, snap.integratedLufs, 0.0)
            assertEquals(Double.NEGATIVE_INFINITY, snap.truePeakDbtp, 0.0)
            assertEquals(0L, snap.gatedBlocks)
            assertEquals(2.0, snap.durationSeconds, 0.01)
        } finally {
            meter.close()
        }
    }

    @Test
    fun truePeak_catchesInterSamplePeak() {
        // fs/4 正弦相位偏移 45°：样本只到 A/√2，样本间峰值才是 A
        val meter = NativeLoudness(sampleRate, 1)
        try {
            val amplitudeDb = 20.0 * log10(0.9)
            feedAll(
                meter,
                toneBytes(1.0, sampleRate / 4.0, amplitudeDb, channelCount = 1,
                    phase = PI / 4, fadeInSeconds = 0.05),
            )
            val snap = meter.snapshot()!!
            assertEquals("samplePeak", amplitudeDb - 3.01, snap.samplePeakDbfs, 0.1)
            assertEquals("truePeak", amplitudeDb, snap.truePeakDbtp, 0.15)
            assertTrue(
                "真峰值应明显高于样本峰值: tp=${snap.truePeakDbtp} sp=${snap.samplePeakDbfs}",
                snap.truePeakDbtp > snap.samplePeakDbfs + 2.5,
            )
        } finally {
            meter.close()
        }
    }

    @Test
    fun relativeGate_excludesQuietSection() {
        // 4s @-20 LUFS + 4s @-50 LUFS：无门限平均约 -23，
        // 相对门限（-10 LU）应剔除安静段，integrated 回到约 -20
        // （过渡块仍在门限内，拉低约 0.16 LU，是规范行为）
        val meter = NativeLoudness(sampleRate, channels)
        try {
            feedAll(meter, toneBytes(4.0, 1000.0, -20.0))
            feedAll(meter, toneBytes(4.0, 1000.0, -50.0))
            val snap = meter.snapshot()!!
            assertEquals("integrated", -20.16, snap.integratedLufs, 0.3)
        } finally {
            meter.close()
        }
    }

    @Test
    fun integrated_needsFirst400msBlock() {
        val meter = NativeLoudness(sampleRate, channels)
        try {
            feedAll(meter, toneBytes(0.1, 1000.0, -20.0))
            val snap = meter.snapshot()!!
            assertEquals(Double.NEGATIVE_INFINITY, snap.integratedLufs, 0.0)
            assertEquals("momentary 已有估计", -20.0, snap.momentaryLufs, 0.5)
        } finally {
            meter.close()
        }
    }

    @Test
    fun reset_clearsAndRefeeds() {
        val meter = NativeLoudness(sampleRate, channels)
        try {
            feedAll(meter, toneBytes(2.0, 1000.0, -14.0))
            assertTrue(meter.reset())
            val cleared = meter.snapshot()!!
            assertEquals(0L, cleared.frames)
            assertEquals(Double.NEGATIVE_INFINITY, cleared.momentaryLufs, 0.0)
            feedAll(meter, toneBytes(1.0, 1000.0, -20.0))
            val snap = meter.snapshot()!!
            assertEquals("momentary", -20.0, snap.momentaryLufs, 0.3)
            assertEquals(1.0, snap.durationSeconds, 0.01)
        } finally {
            meter.close()
        }
    }

    @Test
    fun closedSession_feedZeroSnapshotNull() {
        val meter = NativeLoudness(sampleRate, channels)
        meter.close()
        val input = toneBytes(0.1, 1000.0, -20.0)
        assertEquals(0, meter.feed(directBuffer(input), input.size))
        assertNull(meter.snapshot())
    }
}
