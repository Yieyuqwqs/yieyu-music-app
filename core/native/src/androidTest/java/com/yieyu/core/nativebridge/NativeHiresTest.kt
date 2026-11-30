package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 升频内核的仪器测试（C++ 侧多相 sinc）。
 *
 * 三条把"看起来升了频但其实没升"挡住：
 * 1. 输出帧数比例必须对得上（44.1k → 96k ≈ 2.177 倍）
 * 2. 1kHz 正弦升频后**仍必须是 1kHz**（过零率对得上；频率没变才叫重采样）
 * 3. 输出不出界；目标率等于源率时明确不可用（不假装升频）
 */
class NativeHiresTest {

    private val frameBytes = 4 // PCM16 立体声

    private fun sineBytes(inRate: Int, frames: Int, freq: Double = 1000.0): ByteArray {
        val shorts = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val v = (sin(2.0 * Math.PI * freq * i / inRate) * 12000.0).toInt().toShort()
            shorts[i * 2] = v
            shorts[i * 2 + 1] = v
        }
        val bytes = ByteArray(shorts.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)
        return bytes
    }

    private fun direct(bytes: ByteArray): ByteBuffer =
        ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(bytes)
            flip()
        }

    @Test
    fun sameRate_isRejected() {
        NativeHires(44_100, 2, 44_100).use { hires ->
            assertFalse("目标率与源率相同不该可用（没有意义）", hires.isReady)
        }
    }

    @Test
    fun upsample_ratioAndFrequencyAreCorrect() {
        val inRate = 44_100
        val outRate = 96_000
        val seconds = 1
        val inFrames = inRate * seconds
        NativeHires(inRate, 2, outRate).use { hires ->
            assertTrue("内核没建起来", hires.isReady)
            val dbg = hires.debug()
            assertEquals("应就绪", 1, dbg[0])
            assertTrue("相位数应 > 0", dbg[1] > 0)
            assertEquals(inRate, dbg[2])
            assertEquals(outRate, dbg[3])

            val input = sineBytes(inRate, inFrames)
            val src = direct(input)
            val maxFrames = hires.maxFrames(inFrames)
            val dst = ByteBuffer.allocateDirect(maxFrames * frameBytes).order(ByteOrder.LITTLE_ENDIAN)
            val produced = hires.process(src, inFrames, dst, maxFrames)

            val expected = inFrames.toLong() * outRate / inRate
            val tolerance = expected / 100          // 1%
            assertTrue(
                "输出帧数不对：$produced，期望约 $expected",
                abs(produced - expected) <= tolerance,
            )

            val raw = ByteArray(produced * frameBytes)
            dst.position(0)
            dst.limit(produced * frameBytes)
            dst.get(raw)
            val shorts = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var crossings = 0
            var previous = 0
            var peak = 0
            while (shorts.remaining() >= 2) {
                val left = shorts.get().toInt()
                shorts.get() // 右声道跳过
                if (left > 0 && previous <= 0 || left < 0 && previous >= 0) crossings++
                previous = left
                if (abs(left) > peak) peak = abs(left)
            }
            // 1 秒 1kHz 正弦 ≈ 2000 次过零（首尾各差一两次）
            assertTrue("过零次数 $crossings 偏离 2000 太多，说明频率没保住", abs(crossings - 2000) < 80)
            assertTrue("输出越界：峰值 $peak", peak in 1..32767)
        }
    }
}
