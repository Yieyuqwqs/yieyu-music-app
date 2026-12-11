package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 耳机校正 EQ 的仪器测试：C++ 内核 + C ABI + JNI 整条链。
 *
 * 期望值来自 AutoEq 曲线表的主机数值验证（48k 正弦稳态增益）：
 * HD 600（id 12）全强度 1kHz 约 -6.70dB（前置 -6.3dB + 滤波器叠加），
 * 强度 50% 约 -3.35dB（dB 域一半）。断言另含：目录与 native 一致、
 * 关闭/强度 0 逐字节直通、非法参数拒绝。
 */
class NativeHeadphoneEqTest {

    private val sampleRate = 48_000
    private val frames = sampleRate // 1 秒

    private fun sine(hz: Double, amp: Double = 0.05): ShortArray {
        val pcm = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val v = (amp * 32767 * sin(2 * PI * hz * i / sampleRate)).toInt().toShort()
            pcm[i * 2] = v
            pcm[i * 2 + 1] = v
        }
        return pcm
    }

    private fun direct(shorts: ShortArray): ByteBuffer =
        ByteBuffer.allocateDirect(shorts.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            asShortBuffer().put(shorts)
        }

    private fun run(
        enabled: Boolean,
        profile: Int,
        strength: Float,
        input: ShortArray,
    ): ShortArray {
        NativeHeadphoneEq(sampleRate, 2).use { eq ->
            assertTrue("C 库没加载或创建失败（CMake 是否已加入 headphone_eq 源文件）", eq.isReady)
            assertTrue(eq.setProfile(profile))
            assertTrue(eq.setStrength(strength))
            assertTrue(eq.setEnabled(enabled))
            val inBuffer = direct(input)
            val outBuffer = direct(ShortArray(input.size))
            val done = eq.process(inBuffer, outBuffer, input.size)
            assertEquals(frames, done)
            val out = ShortArray(input.size)
            outBuffer.position(0)
            outBuffer.asShortBuffer().get(out)
            return out
        }
    }

    /** Goertzel 能量（左声道，跳过前半秒等增益平滑稳定） */
    private fun energyAt(pcm: ShortArray, hz: Double): Double {
        val start = sampleRate / 2
        val n = frames - start
        val coeff = 2 * cos(2 * PI * hz / sampleRate)
        var s1 = 0.0
        var s2 = 0.0
        for (i in start until frames) {
            val s0 = pcm[i * 2].toDouble() / 32768.0 + coeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        return (s1 * s1 + s2 * s2 - coeff * s1 * s2) / (n.toDouble() * n / 4.0)
    }

    private fun gainDb(out: ShortArray, input: ShortArray, hz: Double): Double =
        10 * log10(energyAt(out, hz) / energyAt(input, hz))

    @Test
    fun catalog_matchesNative() {
        assertTrue(
            "Kotlin 目录应与 native 曲线表一致",
            NativeHeadphoneEq.catalogMatchesNative,
        )
        assertEquals(21, NativeHeadphoneEq.PROFILES.size)
    }

    @Test
    fun hd600_fullStrength_matchesAutoEqResponse() {
        val input = sine(1000.0)
        val out = run(enabled = true, profile = 12, strength = 1f, input = input)
        val db = gainDb(out, input, 1000.0)
        assertTrue("HD600 1kHz 应约 -6.70dB，实际 ${db}dB", abs(db - (-6.70)) < 0.3)
    }

    @Test
    fun halfStrength_halvesDb() {
        val input = sine(1000.0)
        val out = run(enabled = true, profile = 12, strength = 0.5f, input = input)
        val db = gainDb(out, input, 1000.0)
        assertTrue("HD600 50% 强度 1kHz 应约 -3.35dB，实际 ${db}dB", abs(db - (-3.35)) < 0.3)
    }

    @Test
    fun disabledAndZeroStrength_areByteIdentical() {
        val input = sine(440.0, amp = 0.4)
        assertArrayEquals(input, run(enabled = false, profile = 12, strength = 1f, input = input))
        // 强度 0 从零增益起步即平坦，逐字节直通
        assertArrayEquals(input, run(enabled = true, profile = 12, strength = 0f, input = input))
    }

    @Test
    fun invalidParams_rejected() {
        NativeHeadphoneEq(sampleRate, 2).use { eq ->
            assertTrue(eq.isReady)
            assertFalse(eq.setProfile(-1))
            assertFalse(eq.setProfile(NativeHeadphoneEq.PROFILES.size))
            assertFalse(eq.setStrength(Float.NaN))
            assertFalse(eq.setStrength(Float.POSITIVE_INFINITY))
        }
    }
}
