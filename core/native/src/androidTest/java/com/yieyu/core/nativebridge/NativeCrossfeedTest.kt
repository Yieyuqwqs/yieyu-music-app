package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Crossfeed 的仪器测试：C++ 内核 + C ABI + JNI 整条链。
 *
 * 期望值来自主机数值验证：44.1k 串音延迟 12 样本（0.272ms）；
 * 直流反相（纯侧信号）满强度稳态剩 30%（1-2k，k=0.35）；
 * 左声道 100Hz 正弦满强度时右/左幅度比约 0.51。
 * 另含：关/中置/单声道逐字节直通、非法参数拒绝。
 */
class NativeCrossfeedTest {

    private val sampleRate = 44_100
    private val frames = sampleRate // 1 秒

    private fun direct(shorts: ShortArray): ByteBuffer =
        ByteBuffer.allocateDirect(shorts.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            asShortBuffer().put(shorts)
        }

    private fun run(
        strength: Float,
        input: ShortArray,
        channels: Int = 2,
    ): ShortArray {
        NativeCrossfeed(sampleRate, channels).use { cf ->
            assertTrue("C 库没加载或创建失败（CMake 是否已加入 crossfeed 源文件）", cf.isReady)
            assertTrue(cf.setStrength(strength))
            val inBuffer = direct(input)
            val outBuffer = direct(ShortArray(input.size))
            val done = cf.process(inBuffer, outBuffer, input.size)
            assertEquals(input.size / channels, done)
            val out = ShortArray(input.size)
            outBuffer.position(0)
            outBuffer.asShortBuffer().get(out)
            return out
        }
    }

    @Test
    fun offCenterAndMono_areByteIdentical() {
        val stereo = ShortArray(frames * 2)
        for (i in 0 until frames) {
            stereo[i * 2] = (0.5 * 32767 * sin(2 * PI * 100.0 * i / sampleRate)).toInt().toShort()
            stereo[i * 2 + 1] = (0.3 * 32767 * sin(2 * PI * 300.0 * i / sampleRate)).toInt().toShort()
        }
        assertArrayEquals("强度 0 必须逐字节直通", stereo, run(0f, stereo))

        val center = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val v = (0.6 * 32767 * sin(2 * PI * 100.0 * i / sampleRate)).toInt().toShort()
            center[i * 2] = v
            center[i * 2 + 1] = v
        }
        assertArrayEquals("中置内容满强度也必须逐字节原样", center, run(1f, center))

        val mono = ShortArray(frames) { (it * 37 % 20000 - 10000).toShort() }
        assertArrayEquals("单声道必须逐字节直通", mono, run(1f, mono, channels = 1))
    }

    @Test
    fun delay_is12SamplesAt44100() {
        NativeCrossfeed(sampleRate, 2).use { cf ->
            assertTrue(cf.isReady)
            assertEquals(12, cf.delaySamples())
            assertFalse(cf.setStrength(Float.NaN))
        }
    }

    @Test
    fun dcAntiphase_sideReducedTo30Percent() {
        val input = ShortArray(frames * 2)
        for (i in 0 until frames) {
            input[i * 2] = 10000
            input[i * 2 + 1] = -10000
        }
        val out = run(1f, input)
        val left = out[(frames - 1) * 2].toInt()
        val right = out[(frames - 1) * 2 + 1].toInt()
        assertTrue("直流侧信号应剩约 3000，实际 L=$left", abs(left - 3000) < 60)
        assertTrue("直流侧信号应剩约 -3000，实际 R=$right", abs(right + 3000) < 60)
    }

    @Test
    fun leftOnly100Hz_feedsRightChannel() {
        val input = ShortArray(frames * 2)
        for (i in 0 until frames) {
            input[i * 2] = (0.4 * 32767 * sin(2 * PI * 100.0 * i / sampleRate)).toInt().toShort()
        }
        val out = run(1f, input)
        var leftEnergy = 0.0
        var rightEnergy = 0.0
        for (i in frames / 2 until frames) {
            leftEnergy += out[i * 2].toDouble() * out[i * 2]
            rightEnergy += out[i * 2 + 1].toDouble() * out[i * 2 + 1]
        }
        val ratio = kotlin.math.sqrt(rightEnergy / leftEnergy)
        assertTrue("100Hz 右/左幅度比应约 0.51，实际 $ratio", abs(ratio - 0.51) < 0.03)
    }
}
