package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 高质量变调/变速（相位声码器）的仪器测试：C++ 内核 + C ABI + JNI 整条链。
 * 断言：中性逐字节直通、±6 半音基频正确移动且时长不变、
 * 2x/0.5x 时长正确且音高保持、reset 后尾巴不串。
 */
class NativeVocoderTest {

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

    /** 分块 push/pull 整段并 finish 排空，返回全部产出 */
    private fun run(speed: Float, pitch: Float, input: ShortArray): ShortArray {
        NativeVocoder(sampleRate, 2).use { core ->
            assertTrue(core.isReady)
            assertTrue(core.setSpeedPitch(speed, pitch))
            val inBuffer = direct(input)
            val outBuffer = ByteBuffer.allocateDirect(8192 * 2 * 2)
                .order(ByteOrder.LITTLE_ENDIAN)
            val collected = mutableListOf<Short>()
            fun drain() {
                while (true) {
                    outBuffer.clear()
                    val pulled = core.pull(outBuffer, 8192)
                    if (pulled == 0) break
                    outBuffer.position(0)
                    val shorts = ShortArray(pulled * 2)
                    outBuffer.asShortBuffer().get(shorts)
                    collected.addAll(shorts.toList())
                }
            }
            var pushedFrames = 0
            val totalFrames = input.size / 2
            while (pushedFrames < totalFrames) {
                inBuffer.position(pushedFrames * 4)
                val chunk = minOf(4096, totalFrames - pushedFrames)
                val consumed = core.push(inBuffer, chunk)
                pushedFrames += consumed
                drain()
                if (consumed == 0) break
            }
            core.finish()
            drain()
            assertTrue(core.ended())
            return collected.toShortArray()
        }
    }

    private fun goertzel(pcm: ShortArray, freq: Double, fromFrame: Int): Double {
        val w = 2 * PI * freq / sampleRate
        val coeff = 2 * cos(w)
        var s1 = 0.0
        var s2 = 0.0
        var count = 0
        for (i in fromFrame * 2 until pcm.size step 2) {
            val s = pcm[i] / 32768.0 + coeff * s1 - s2
            s2 = s1
            s1 = s
            count++
        }
        val power = s1 * s1 + s2 * s2 - coeff * s1 * s2
        return sqrt(maxOf(0.0, power)) * 2 / count
    }

    @Test
    fun neutralIsByteIdentical() {
        val input = sine(440.0, 0.5, 10_000)
        assertArrayEquals(input, run(1f, 1f, input))
    }

    @Test
    fun pitchUpSixSemitones() {
        val out = run(1f, NativeVocoder.MAX_PITCH, sine(440.0, 0.5, sampleRate * 2))
        assertTrue(abs(out.size / 2 - sampleRate * 2) < sampleRate / 20)
        assertTrue(goertzel(out, 622.25, sampleRate / 2) > 0.3)
        assertTrue(
            goertzel(out, 622.25, sampleRate / 2) >
                goertzel(out, 440.0, sampleRate / 2) * 3,
        )
    }

    @Test
    fun pitchDownSixSemitones() {
        val out = run(1f, NativeVocoder.MIN_PITCH, sine(440.0, 0.5, sampleRate * 2))
        assertTrue(goertzel(out, 311.13, sampleRate / 2) > 0.3)
    }

    @Test
    fun speedDoubleAndHalfKeepPitch() {
        val fast = run(2f, 1f, sine(440.0, 0.5, sampleRate * 2))
        assertTrue(abs(fast.size / 2 - sampleRate) < sampleRate / 20)
        assertTrue(goertzel(fast, 440.0, sampleRate / 4) > 0.3)

        val slow = run(0.5f, 1f, sine(440.0, 0.5, sampleRate))
        assertTrue(abs(slow.size / 2 - sampleRate * 2) < sampleRate / 20)
        assertTrue(goertzel(slow, 440.0, sampleRate / 2) > 0.3)
    }

    @Test
    fun resetFlushesTail() {
        NativeVocoder(sampleRate, 2).use { core ->
            assertTrue(core.setSpeedPitch(1f, NativeVocoder.MAX_PITCH))
            val loud = direct(sine(440.0, 0.9, sampleRate))
            val outBuffer = ByteBuffer.allocateDirect(8192 * 2 * 2)
                .order(ByteOrder.LITTLE_ENDIAN)
            var pushed = 0
            while (pushed < sampleRate) {
                loud.position(pushed * 4)
                pushed += core.push(loud, minOf(4096, sampleRate - pushed))
                while (true) {
                    outBuffer.clear()
                    if (core.pull(outBuffer, 8192) == 0) break
                }
            }
            assertTrue(core.reset())
            val silence = direct(ShortArray(sampleRate * 2))
            pushed = 0
            var peak = 0
            while (pushed < sampleRate) {
                silence.position(pushed * 4)
                pushed += core.push(silence, minOf(4096, sampleRate - pushed))
                while (true) {
                    outBuffer.clear()
                    val pulled = core.pull(outBuffer, 8192)
                    if (pulled == 0) break
                    outBuffer.position(0)
                    val shorts = ShortArray(pulled * 2)
                    outBuffer.asShortBuffer().get(shorts)
                    peak = maxOf(peak, shorts.maxOf { abs(it.toInt()) })
                }
            }
            assertEquals(0, peak)
        }
    }
}
