package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 修复内核（去削波 + 降噪）的仪器测试：C++ 内核 + C ABI + JNI 整条链。
 *
 * 期望值来自主机数值验证（g++ 直接编 restore.h 跑合成信号）：
 * 两项都关时延迟 2048 帧逐字节直通；440Hz 正弦 1.4 倍过载削波后
 * 修复误差约为削波误差的 0.37 倍；恒定嘶声强度 1 压低约 19dB
 * 且 1kHz 正弦只动 0.03dB；静音前奏后嘶声同样压低约 20dB
 * （重播种路径）；持续音 20 秒不被学成噪声吃掉。
 */
class NativeRestoreTest {

    private val sampleRate = 44_100

    private fun direct(shorts: ShortArray): ByteBuffer =
        ByteBuffer.allocateDirect(shorts.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            asShortBuffer().put(shorts)
        }

    private fun run(
        input: ShortArray,
        channels: Int,
        declipEnabled: Boolean = false,
        declipStrength: Float = NativeRestore.DEFAULT_DECLIP_STRENGTH,
        denoiseEnabled: Boolean = false,
        denoiseStrength: Float = NativeRestore.DEFAULT_DENOISE_STRENGTH,
    ): ShortArray {
        NativeRestore(sampleRate, channels).use { restore ->
            assertTrue(
                "C 库没加载或创建失败（CMake 是否已加入 restore 源文件）",
                restore.isReady,
            )
            assertTrue(
                restore.setParams(
                    declipEnabled, declipStrength, denoiseEnabled, denoiseStrength,
                ),
            )
            val inBuffer = direct(input)
            val outBuffer = direct(ShortArray(input.size))
            val done = restore.process(inBuffer, outBuffer, input.size)
            assertEquals(input.size / channels, done)
            val out = ShortArray(input.size)
            outBuffer.position(0)
            outBuffer.asShortBuffer().get(out)
            return out
        }
    }

    private fun latency(channels: Int): Int =
        NativeRestore(sampleRate, channels).use { it.latencyFrames() }

    private fun rms(values: ShortArray, from: Int, until: Int): Double {
        var sum = 0.0
        for (i in from until until) {
            val x = values[i] / 32768.0
            sum += x * x
        }
        return sqrt(sum / (until - from))
    }

    @Test
    fun bothOff_delayedByteIdentical() {
        val random = Random(1)
        val input = ShortArray(sampleRate * 2) {
            (random.nextInt(60_000) - 30_000).toShort()
        }
        val out = run(input, channels = 2)
        val lat = latency(2)
        assertTrue("延迟应为正帧数", lat > 0)
        for (i in 0 until lat * 2) assertEquals(0, out[i].toInt())
        for (i in 0 until input.size - lat * 2) {
            assertEquals("关闭必须逐字节直通（延迟 $lat 帧）", input[i], out[i + lat * 2])
        }
    }

    @Test
    fun declip_repairsClippedSine() {
        val frames = sampleRate * 2
        val input = ShortArray(frames * 2)
        val original = DoubleArray(frames)
        for (i in 0 until frames) {
            val x = 1.4 * sin(2 * PI * 440.0 * i / sampleRate)
            original[i] = x
            val clipped = x.coerceIn(-1.0, 1.0)
            input[i * 2] = (clipped * 32767).toInt().toShort()
            input[i * 2 + 1] = input[i * 2]
        }
        val out = run(input, channels = 2, declipEnabled = true, declipStrength = 1f)
        val lat = latency(2)
        val headroom = 1.0 - 0.18 // 强度 1 时湿声余量（内核约定）
        var errOut = 0.0
        var errIn = 0.0
        var count = 0
        for (i in sampleRate / 2 until frames - lat) {
            val ref = original[i] * headroom
            val repaired = out[(i + lat) * 2] / 32768.0
            val clipped = input[i * 2] / 32768.0 * headroom
            errOut += (repaired - ref) * (repaired - ref)
            errIn += (clipped - ref) * (clipped - ref)
            count++
        }
        val ratio = sqrt(errOut / errIn)
        assertTrue("修复误差应显著小于削波误差（主机实测约 0.37），实际 $ratio", ratio < 0.5)
    }

    @Test
    fun denoise_lowersHissFloorKeepsSine() {
        val random = Random(7)
        fun hiss(): Double {
            // Box-Muller 近似高斯嘶声 σ=0.03
            val u = random.nextDouble().coerceAtLeast(1e-9)
            val v = random.nextDouble()
            return 0.03 * sqrt(-2 * kotlin.math.ln(u)) * kotlin.math.cos(2 * PI * v)
        }
        val frames = sampleRate * 4
        val input = ShortArray(frames * 2)
        for (i in 0 until frames) {
            var x = hiss()
            if (i in sampleRate until sampleRate * 3) {
                x += 0.5 * sin(2 * PI * 1000.0 * i / sampleRate)
            }
            val v = (x.coerceIn(-1.0, 1.0) * 32767).toInt().toShort()
            input[i * 2] = v
            input[i * 2 + 1] = v
        }
        val out = run(input, channels = 2, denoiseEnabled = true, denoiseStrength = 1f)
        val lat = latency(2)
        val hissIn = rms(input, sampleRate * 7 / 2 * 2, frames * 2 - 100)
        val hissOut = rms(out, (sampleRate * 7 / 2 + lat) * 2, frames * 2 - 100)
        val hissDb = 20 * log10(hissOut / hissIn)
        assertTrue("嘶声应压低 8dB 以上（主机实测约 19dB），实际 $hissDb", hissDb < -8)
        val sineIn = rms(input, sampleRate * 2 * 2, sampleRate * 5 / 2 * 2)
        val sineOut = rms(out, (sampleRate * 2 + lat) * 2, (sampleRate * 5 / 2 + lat) * 2)
        val sineDb = 20 * log10(sineOut / sineIn)
        assertTrue("正弦电平应基本不动，实际 $sineDb dB", abs(sineDb) < 1.5)
    }

    @Test
    fun invalidParams_rejected() {
        NativeRestore(sampleRate, 2).use { restore ->
            assertTrue(restore.isReady)
            assertTrue(restore.setParams(true, 0.7f, true, 0.5f))
            assertFalse(restore.setParams(true, Float.NaN, true, 0.5f))
            assertFalse(restore.setParams(true, 0.7f, true, Float.POSITIVE_INFINITY))
        }
    }
}
