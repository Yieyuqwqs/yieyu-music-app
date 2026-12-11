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
 * 人声消除 / 伴奏 + 人声增强的仪器测试：C++ 内核 + C ABI + JNI 整条链。
 *
 * 合成信号把三件事分开摆：440Hz 中置“人声”、1320Hz side“伴奏”
 * （L=+s、R=-s）、55Hz 中置低频。断言：
 * 1. 伴奏模式人声频段显著下降，side 与低频保留；
 * 2. 增强模式人声频段上升，side 不动；
 * 3. 原唱直通 / 强度 0 在固定延迟后逐字节一致；
 * 4. 单声道如实直通且 canSeparate=false；
 * 5. 就地处理与 in!=out 结果一致。
 */
class NativeVocalTest {

    private val sampleRate = 44_100
    private val frames = sampleRate // 1 秒

    /** L = 人声 + 低频 + side，R = 人声 + 低频 - side */
    private fun synth(channels: Int = 2): ShortArray {
        val pcm = ShortArray(frames * channels)
        for (i in 0 until frames) {
            val t = i.toDouble() / sampleRate
            val vocal = 0.35 * sin(2 * PI * 440.0 * t)
            val bass = 0.20 * sin(2 * PI * 55.0 * t)
            val side = 0.25 * sin(2 * PI * 1320.0 * t)
            pcm[i * channels] = ((vocal + bass + side) * 32767).toInt().toShort()
            if (channels >= 2) {
                pcm[i * channels + 1] = ((vocal + bass - side) * 32767).toInt().toShort()
            }
        }
        return pcm
    }

    private fun direct(shorts: ShortArray): ByteBuffer =
        ByteBuffer.allocateDirect(shorts.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            asShortBuffer().put(shorts)
        }

    private fun readShorts(buffer: ByteBuffer, count: Int): ShortArray {
        val out = ShortArray(count)
        buffer.position(0)
        buffer.asShortBuffer().get(out)
        return out
    }

    /** 分块喂入整段（块大小不整除 hop，顺带验证延迟与块大小无关） */
    private fun run(
        mode: Int,
        strength: Float,
        input: ShortArray,
        channels: Int = 2,
        inPlace: Boolean = false,
    ): ShortArray {
        NativeVocal(sampleRate, channels).use { vocal ->
            assertTrue("C 库没加载或创建失败（CMake 是否已加入 vocal 源文件）", vocal.isReady)
            assertTrue(vocal.setStrength(strength))
            assertTrue(vocal.setMode(mode))
            val inBuffer = direct(input)
            val outBuffer = if (inPlace) inBuffer else direct(ShortArray(input.size))
            val chunkFrames = 1000
            var pos = 0
            while (pos < frames) {
                val n = minOf(chunkFrames, frames - pos)
                inBuffer.position(pos * channels * 2)
                outBuffer.position(pos * channels * 2)
                val done = vocal.process(inBuffer, outBuffer, n * channels)
                assertEquals("每块应处理完整帧数", n, done)
                pos += n
            }
            return readShorts(outBuffer, input.size)
        }
    }

    /** Goertzel 能量（左声道，跳过前半秒等掩蔽/淡入稳定） */
    private fun energyAt(pcm: ShortArray, hz: Double, channels: Int = 2): Double {
        val start = sampleRate / 2
        val n = frames - start
        val coeff = 2 * cos(2 * PI * hz / sampleRate)
        var s1 = 0.0
        var s2 = 0.0
        for (i in start until frames) {
            val s0 = pcm[i * channels].toDouble() / 32768.0 + coeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        return (s1 * s1 + s2 * s2 - coeff * s1 * s2) / (n.toDouble() * n / 4.0)
    }

    private fun db(ratio: Double): Double = 10 * log10(ratio)

    @Test
    fun accompaniment_suppressesCenterVocal_keepsSideAndBass() {
        val input = synth()
        val out = run(NativeVocal.MODE_ACCOMPANIMENT, 1f, input)
        val vocalDb = db(energyAt(out, 440.0) / energyAt(input, 440.0))
        val sideDb = db(energyAt(out, 1320.0) / energyAt(input, 1320.0))
        val bassDb = db(energyAt(out, 55.0) / energyAt(input, 55.0))
        assertTrue("伴奏模式人声应下降 >15dB，实际 ${vocalDb}dB", vocalDb < -15.0)
        assertTrue("side 伴奏应保留，实际 ${sideDb}dB", abs(sideDb) < 1.0)
        assertTrue("中置低频应保留，实际 ${bassDb}dB", abs(bassDb) < 1.5)
    }

    @Test
    fun enhance_boostsCenterVocal_keepsSide() {
        val input = synth()
        val out = run(NativeVocal.MODE_ENHANCE, 1f, input)
        val vocalDb = db(energyAt(out, 440.0) / energyAt(input, 440.0))
        val sideDb = db(energyAt(out, 1320.0) / energyAt(input, 1320.0))
        assertTrue("增强模式人声应上升 >3dB，实际 ${vocalDb}dB", vocalDb > 3.0)
        assertTrue("side 应保留，实际 ${sideDb}dB", abs(sideDb) < 1.0)
    }

    @Test
    fun original_isByteIdenticalAfterFixedLatency() {
        val input = synth()
        NativeVocal(sampleRate, 2).use { vocal ->
            assertTrue(vocal.isReady)
            assertTrue(vocal.canSeparate())
            assertEquals("44.1k 固定延迟应为 2048 帧", 2048, vocal.latencyFrames())
            assertFalse("非法模式应被拒绝", vocal.setMode(7))
            assertFalse("NaN 强度应被拒绝", vocal.setStrength(Float.NaN))
        }
        val out = run(NativeVocal.MODE_ORIGINAL, 1f, input)
        val latencySamples = 2048 * 2
        assertTrue(
            "延迟段应为静音",
            out.copyOfRange(0, latencySamples).all { it == 0.toShort() },
        )
        assertArrayEquals(
            "直通在延迟后必须逐字节一致",
            input.copyOfRange(0, input.size - latencySamples),
            out.copyOfRange(latencySamples, out.size),
        )
    }

    @Test
    fun strengthZero_equalsBypass() {
        val input = synth()
        val out = run(NativeVocal.MODE_ACCOMPANIMENT, 0f, input)
        val latencySamples = 2048 * 2
        assertArrayEquals(
            "强度 0 应与直通一致（延迟对齐后逐字节）",
            input.copyOfRange(0, input.size - latencySamples),
            out.copyOfRange(latencySamples, out.size),
        )
    }

    @Test
    fun inPlace_matchesOutOfPlace() {
        val input = synth()
        val a = run(NativeVocal.MODE_ACCOMPANIMENT, 0.8f, input, inPlace = false)
        val b = run(NativeVocal.MODE_ACCOMPANIMENT, 0.8f, input, inPlace = true)
        assertArrayEquals("就地处理应与 in!=out 一致", a, b)
    }

    @Test
    fun mono_passesThroughAndReportsCannotSeparate() {
        val input = synth(channels = 1)
        NativeVocal(sampleRate, 1).use { vocal ->
            assertTrue(vocal.isReady)
            assertFalse("单声道应如实报告无法分离", vocal.canSeparate())
            assertEquals("单声道直通无延迟", 0, vocal.latencyFrames())
        }
        val out = run(NativeVocal.MODE_ACCOMPANIMENT, 1f, input, channels = 1)
        assertArrayEquals("单声道必须逐字节直通", input, out)
    }
}
