package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 四段压缩 + 激励器的仪器测试：C++ 内核 + C ABI + JNI 整条链。
 * 断言：关闭逐字节直通、平坦预设幅频近似透明、阈值上压缩显著、
 * 阈值下不压、激励生成三次谐波、软限幅不顶满量程、预设表可读。
 */
class NativeMultibandTest {

    private val sampleRate = 48_000

    private fun sine(freq: Double, amp: Double, frames: Int): ShortArray {
        val pcm = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val s = (amp * 32767 * sin(2 * PI * freq * i / sampleRate))
                .toInt().toShort()
            pcm[i * 2] = s
            pcm[i * 2 + 1] = s
        }
        return pcm
    }

    private fun direct(shorts: ShortArray): ByteBuffer =
        ByteBuffer.allocateDirect(shorts.size * 2)
            .order(ByteOrder.LITTLE_ENDIAN).apply {
                asShortBuffer().put(shorts)
            }

    private fun run(
        params: NativeMultiband.Params,
        enabled: Boolean,
        input: ShortArray,
    ): ShortArray {
        NativeMultiband(sampleRate, 2).use { core ->
            assertTrue(core.isReady)
            assertTrue(core.setParams(enabled, params))
            val buffer = direct(input)
            val frames = core.process(buffer, buffer, input.size)
            assertEquals(input.size / 2, frames)
            val out = ShortArray(input.size)
            buffer.position(0)
            buffer.asShortBuffer().get(out)
            return out
        }
    }

    private fun rmsDb(pcm: ShortArray, fromFrame: Int): Double {
        var energy = 0.0
        var count = 0
        for (i in fromFrame * 2 until pcm.size step 2) {
            val x = pcm[i] / 32768.0
            energy += x * x
            count++
        }
        return 10 * log10(energy / count + 1e-18)
    }

    @Test
    fun disabledIsByteIdentical() {
        val input = sine(1000.0, 0.5, sampleRate)
        val out = run(NativeMultiband.Params(), enabled = false, input)
        assertArrayEquals(input, out)
    }

    @Test
    fun flatPresetIsNearTransparent() {
        val flat = NativeMultiband.presetParams(NativeMultiband.PRESET_FLAT)
        assertNotNull(flat)
        val input = sine(1000.0, 0.5, sampleRate)
        val out = run(flat!!, enabled = true, input)
        val delta = rmsDb(out, sampleRate / 2) - rmsDb(input, sampleRate / 2)
        assertTrue("flat delta $delta dB", abs(delta) < 0.5)
    }

    @Test
    fun compressionAboveThresholdAndNoneBelow() {
        val params = NativeMultiband.Params(
            thresholdDb = List(4) { -20f },
            ratio = List(4) { 4f },
        )
        val loud = sine(100.0, 0.5, sampleRate * 2)
        val compressed = run(params, enabled = true, loud)
        val flat = run(NativeMultiband.Params(), enabled = true, loud)
        val gr = rmsDb(compressed, sampleRate) - rmsDb(flat, sampleRate)
        assertTrue("gain reduction $gr dB", gr < -7.0 && gr > -14.0)

        val quiet = sine(100.0, 0.01, sampleRate)
        val quietOut = run(params, enabled = true, quiet)
        val delta = rmsDb(quietOut, sampleRate / 2) - rmsDb(quiet, sampleRate / 2)
        assertTrue("below threshold delta $delta dB", abs(delta) < 0.5)
    }

    @Test
    fun exciterGeneratesHarmonicAndLimiterNeverFullScale() {
        val input = sine(2000.0, 0.3, sampleRate)
        val withExciter = run(
            NativeMultiband.Params(exciter = 1f), enabled = true, input,
        )
        val without = run(NativeMultiband.Params(), enabled = true, input)
        fun goertzel(pcm: ShortArray, freq: Double): Double {
            val w = 2 * PI * freq / sampleRate
            val coeff = 2 * kotlin.math.cos(w)
            var s1 = 0.0
            var s2 = 0.0
            var count = 0
            for (i in sampleRate / 2 * 2 until pcm.size step 2) {
                val s = pcm[i] / 32768.0 + coeff * s1 - s2
                s2 = s1
                s1 = s
                count++
            }
            val power = s1 * s1 + s2 * s2 - coeff * s1 * s2
            return kotlin.math.sqrt(maxOf(0.0, power)) * 2 / count
        }
        assertTrue(goertzel(withExciter, 6000.0) > goertzel(without, 6000.0) * 5)

        val bass = NativeMultiband.presetParams(NativeMultiband.PRESET_BASS)!!
        val hot = run(bass, enabled = true, sine(60.0, 0.99, sampleRate))
        assertTrue(hot.all { abs(it.toInt()) < 32767 })
    }

    @Test
    fun presetTableReadableAndInvalidRejected() {
        for (preset in 0 until NativeMultiband.PRESET_COUNT) {
            assertNotNull(NativeMultiband.presetParams(preset))
        }
        assertNull(NativeMultiband.presetParams(NativeMultiband.PRESET_COUNT))
    }
}
