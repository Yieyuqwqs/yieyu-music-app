package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 动态范围扩展器的仪器测试：C++ 内核 + C ABI + JNI 整条链。
 * 断言：关闭逐字节直通、向下扩展阈值下按比率压低/阈值上不变、
 * 向上扩展阈值上抬高且不削波、静音不爆。
 * （主机数值验证见 test/host/expander_host_test.cpp）
 */
class NativeExpanderTest {

    private val sampleRate = 48_000

    private fun sineDb(freq: Double, peakDb: Double, frames: Int): ShortArray {
        val amp = 10.0.pow(peakDb / 20.0)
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
        params: NativeExpander.Params,
        enabled: Boolean,
        input: ShortArray,
    ): ShortArray {
        NativeExpander(sampleRate, 2).use { core ->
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

    private fun tailPeakDb(pcm: ShortArray): Double {
        val frames = pcm.size / 2
        var peak = 0
        for (frame in frames * 3 / 4 until frames) {
            peak = maxOf(peak, abs(pcm[frame * 2].toInt()))
        }
        return 20 * log10(peak / 32768.0 + 1e-12)
    }

    @Test
    fun disabledIsByteIdentical() {
        val input = sineDb(1000.0, -10.0, sampleRate)
        val out = run(NativeExpander.Params(), enabled = false, input)
        assertArrayEquals(input, out)
    }

    @Test
    fun downwardBelowThresholdIsAttenuatedByRatio() {
        // 输入 -34dB、阈值 -24、比率 2 → 稳态约 -44dB
        val input = sineDb(1000.0, -34.0, sampleRate * 2)
        val out = run(
            NativeExpander.Params(
                mode = NativeExpander.MODE_DOWNWARD,
                thresholdDb = -24f,
                ratio = 2f,
                attackMs = 1f,
                releaseMs = 50f,
            ),
            enabled = true,
            input,
        )
        assertEquals(-44.0, tailPeakDb(out), 1.5)
    }

    @Test
    fun downwardAboveThresholdUntouched() {
        val input = sineDb(1000.0, -10.0, sampleRate)
        val out = run(
            NativeExpander.Params(
                mode = NativeExpander.MODE_DOWNWARD,
                thresholdDb = -24f,
                ratio = 2f,
                attackMs = 1f,
                releaseMs = 50f,
            ),
            enabled = true,
            input,
        )
        // 包络建立后尾部逐样本一致
        val tailStart = input.size / 2
        assertArrayEquals(
            input.copyOfRange(tailStart, input.size),
            out.copyOfRange(tailStart, out.size),
        )
    }

    @Test
    fun upwardAboveThresholdBoostsWithoutClipping() {
        // 输入 -20dB、阈值 -30、比率 1.5 → 稳态约 -15dB
        val input = sineDb(1000.0, -20.0, sampleRate * 2)
        val out = run(
            NativeExpander.Params(
                mode = NativeExpander.MODE_UPWARD,
                thresholdDb = -30f,
                ratio = 1.5f,
                attackMs = 1f,
                releaseMs = 50f,
            ),
            enabled = true,
            input,
        )
        assertEquals(-15.0, tailPeakDb(out), 1.5)

        // 大信号向上扩展不顶满量程（软限幅）
        val loud = sineDb(1000.0, -3.0, sampleRate)
        val loudOut = run(
            NativeExpander.Params(
                mode = NativeExpander.MODE_UPWARD,
                thresholdDb = -24f,
                ratio = 4f,
                attackMs = 1f,
                releaseMs = 50f,
            ),
            enabled = true,
            loud,
        )
        val peak = loudOut.maxOf { abs(it.toInt()) }
        assertTrue("peak $peak", peak <= 32112)
    }

    @Test
    fun silenceStaysSilence() {
        val input = ShortArray(sampleRate * 2)
        val out = run(
            NativeExpander.Params(ratio = 4f),
            enabled = true,
            input,
        )
        assertTrue(out.all { it.toInt() == 0 })
    }
}
