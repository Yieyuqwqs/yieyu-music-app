package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 空气感激励器的仪器测试：C++ 内核 + C ABI + JNI 整条链。
 * 数值口径的主机实测在 core/native/src/test/host/air_host_test.cpp。 */
class NativeAirTest {

    private val sampleRate = 44_100
    private val frames = sampleRate

    private fun direct(shorts: ShortArray): ByteBuffer =
        ByteBuffer.allocateDirect(shorts.size * 2)
            .order(ByteOrder.LITTLE_ENDIAN).apply {
                asShortBuffer().put(shorts)
            }

    private fun run(enabled: Boolean, amount: Float, input: ShortArray): ShortArray {
        NativeAir(sampleRate, 2).use { air ->
            assertTrue("C 库没加载或创建失败（CMake 是否已加入 air 源文件）", air.isReady)
            assertTrue(air.setParams(enabled, amount))
            val inBuffer = direct(input)
            val outBuffer = direct(ShortArray(input.size))
            val done = air.process(inBuffer, outBuffer, input.size)
            assertEquals(input.size / 2, done)
            val out = ShortArray(input.size)
            outBuffer.position(0)
            outBuffer.asShortBuffer().get(out)
            return out
        }
    }

    private fun sine(freq: Double, amp: Double): ShortArray {
        val pcm = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val v = (amp * 32767 * sin(2 * PI * freq * i / sampleRate))
                .toInt().toShort()
            pcm[i * 2] = v
            pcm[i * 2 + 1] = v
        }
        return pcm
    }

    @Test
    fun disabled_isByteIdentical() {
        val input = sine(6000.0, 0.5)
        assertArrayEquals("默认关必须逐字节直通", input, run(false, 1f, input))
    }

    @Test
    fun enabled_addsWetAndLimitsPeak() {
        val input = sine(6000.0, 0.99)
        val out = run(true, 1f, input)
        var peak = 0
        var wetEnergy = 0.0
        for (i in out.indices) {
            peak = maxOf(peak, abs(out[i].toInt()))
            val d = (out[i] - input[i]) / 32768.0
            wetEnergy += d * d
        }
        assertTrue("软限幅峰值封顶 0.98", peak <= (0.98 * 32768).toInt() + 1)
        assertTrue("湿声确实混回", sqrt(wetEnergy / out.size) > 0.001)
    }

    @Test
    fun nanAmount_rejected() {
        NativeAir(sampleRate, 2).use { air ->
            assertTrue(air.isReady)
            assertFalse(air.setParams(true, Float.NaN))
            assertTrue(air.setParams(true, 0.5f))
        }
    }
}
