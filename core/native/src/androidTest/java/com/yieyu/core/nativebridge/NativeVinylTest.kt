package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 味精（vinyl）的仪器测试：C++ 内核 + C ABI + 交错/平面转换整条链。
 *
 * 重点只有四条——这几条错了，真机上就是"开了没效果"或"开了有电流声"：
 * 1. 关闭时逐字节直通（不能偷偷改样本）
 * 2. 打开后确实改了声音（否则等于没接线）
 * 3. 输出不出界、不含 NaN（NaN 会变成刺耳的爆音）
 * 4. 参数不变时结果可复现（同一输入两次结果一致，便于回归）
 */
class NativeVinylTest {

    private val sampleRate = 44_100
    private val channels = 2

    private fun tone(frames: Int, freq: Double = 440.0, amplitude: Double = 12000.0): ByteArray {
        val shorts = ShortArray(frames * channels)
        for (frame in 0 until frames) {
            val value = (Math.sin(2.0 * Math.PI * freq * frame / sampleRate) * amplitude).toInt().toShort()
            for (channel in 0 until channels) shorts[frame * channels + channel] = value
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

    private fun rms(bytes: ByteArray): Double {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var sum = 0.0
        var count = 0
        while (buffer.hasRemaining()) {
            val value = buffer.get().toDouble() / 32768.0
            sum += value * value
            count++
        }
        return if (count == 0) 0.0 else sqrt(sum / count)
    }

    @Test
    fun disabled_isByteIdentical() {
        NativeVinyl(sampleRate, channels).use { vinyl ->
            assertTrue("C 库没加载或创建失败", vinyl.isReady)
            vinyl.setAmount(1f)
            vinyl.setFlags(enabled = false)

            val input = tone(1024)
            val output = ByteBuffer.allocateDirect(input.size).order(ByteOrder.LITTLE_ENDIAN)
            val frames = vinyl.process(direct(input), output, input.size / 2)
            assertEquals("关闭时也应处理完整块", 1024, frames)

            val out = ByteArray(input.size)
            output.position(0)
            output.get(out)
            assertArrayEquals("关闭状态必须逐字节直通", input, out)
        }
    }

    @Test
    fun enabled_changesTheSound() {
        NativeVinyl(sampleRate, channels).use { vinyl ->
            assertTrue(vinyl.isReady)
            vinyl.setAmount(1f)
            vinyl.setFlags(tube = true, noise = true, wow = true, quality = true, lpf = false, enabled = true)

            val input = tone(4096)
            val output = ByteBuffer.allocateDirect(input.size).order(ByteOrder.LITTLE_ENDIAN)
            vinyl.process(direct(input), output, input.size / 2)

            val out = ByteArray(input.size)
            output.position(0)
            output.get(out)

            // 必须真的变了，且变化不是"整块被清零"
            assertTrue("开启后输出与输入完全一致，说明味精没接上", !input.contentEquals(out))
            assertTrue("输出 RMS 接近 0，说明被静音了而不是加料", rms(out) > 0.01)
        }
    }

    @Test
    fun output_staysInRange() {
        NativeVinyl(sampleRate, channels).use { vinyl ->
            assertTrue(vinyl.isReady)
            vinyl.setAmount(1f)
            vinyl.setFlags(enabled = true)

            // 满刻度方波最容易把整形器打出界
            val frames = 2048
            val shorts = ShortArray(frames * channels) { if ((it / channels) % 2 == 0) 32767 else -32768 }
            val bytes = ByteArray(shorts.size * 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)

            val output = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN)
            vinyl.process(direct(bytes), output, shorts.size)

            val out = ByteArray(bytes.size)
            output.position(0)
            output.get(out)
            val check = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var peak = 0
            while (check.hasRemaining()) {
                val value = abs(check.get().toInt())
                if (value > peak) peak = value
            }
            assertTrue("输出越界（会出现刺耳爆音）：峰值 $peak", peak <= 32767)
        }
    }

    @Test
    fun sameParams_areReproducible() {
        fun run(): ByteArray {
            NativeVinyl(sampleRate, channels).use { vinyl ->
                vinyl.setAmount(0.6f)
                vinyl.setFlags(enabled = true)
                vinyl.reset()
                val input = tone(2048)
                val output = ByteBuffer.allocateDirect(input.size).order(ByteOrder.LITTLE_ENDIAN)
                vinyl.process(direct(input), output, input.size / 2)
                val out = ByteArray(input.size)
                output.position(0)
                output.get(out)
                return out
            }
        }
        assertArrayEquals("相同参数与输入应产生相同输出（否则无法回归）", run(), run())
    }
}
