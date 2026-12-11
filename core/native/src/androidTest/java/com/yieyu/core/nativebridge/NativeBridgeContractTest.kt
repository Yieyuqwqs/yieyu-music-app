package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 桥接契约仪器测试：非法参数必须在 Kotlin 侧被拒（不进 JNI、不崩、不静默错读）。
 * 以前 offset/length/字节序都不校验，传错就是 native 越界或大端被按小端解释。
 */
class NativeBridgeContractTest {

    private val sampleRate = 44_100
    private val channels = 2

    private fun direct(bytes: ByteArray, order: ByteOrder = ByteOrder.LITTLE_ENDIAN): ByteBuffer =
        ByteBuffer.allocateDirect(bytes.size).order(order).apply {
            put(bytes)
            flip()
        }

    private fun toneBytes(frames: Int): ByteArray {
        val shorts = ShortArray(frames * channels) { (it * 37 % 20_000 - 10_000).toShort() }
        val bytes = ByteArray(shorts.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)
        return bytes
    }

    @Test
    fun sessionFeed_rejectsInvalidRangesAndBigEndian() {
        assumeTrue(NativeAudioBridge.isAvailable)
        NativeAudioSession(sampleRate, channels).use { session ->
            assertTrue(session.isReady)
            val input = toneBytes(256)
            val output = direct(ByteArray(input.size))
            // offset 越界 / length 超窗 / 负数 / 非整帧
            assertNull(session.feed(direct(input), input.size, 4, output, 0, 1f, false))
            assertNull(session.feed(direct(input), 0, input.size + 4, output, 0, 1f, false))
            assertNull(session.feed(direct(input), -4, input.size, output, 0, 1f, false))
            assertNull(session.feed(direct(input), 0, input.size - 2, output, 0, 1f, false))
            assertNull(session.feed(direct(input), 2, input.size - 4, output, 0, 1f, false))
            // 大端 buffer 拒绝，不静默按小端解释
            assertNull(
                session.feed(
                    direct(input, ByteOrder.BIG_ENDIAN), 0, input.size, output, 0, 1f, false,
                ),
            )
            // 非 direct 拒绝
            val heap = ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN)
            assertNull(session.feed(heap, 0, input.size, output, 0, 1f, false))
            // 合法调用仍可用（NaN gain 按 1.0，不静音）
            val stats = session.feed(direct(input), 0, input.size, output, 0, Float.NaN, true)
            assertTrue(stats != null && stats.peak > 0f)
        }
    }

    @Test
    fun sessionFeed_honorsPositionWindow() {
        assumeTrue(NativeAudioBridge.isAvailable)
        NativeAudioSession(sampleRate, channels).use { session ->
            val input = toneBytes(256)
            val buffer = direct(input)
            buffer.position(16)
            val output = direct(ByteArray(input.size))
            val stats = session.feed(buffer, 16, input.size - 16, output, 0, 1f, false)
            assertTrue(stats != null)
            val result = ByteArray(input.size - 16)
            output.position(0)
            output.get(result)
            assertArrayEquals(input.copyOfRange(16, input.size), result)
        }
    }

    @Test
    fun eq31Process_honorsPositionAndRejectsBigEndian() {
        assumeTrue(NativeAudioBridge.isAvailable)
        NativeEq31(sampleRate, channels).use { eq ->
            assertTrue(eq.isReady)
            eq.setEnabled(false)
            val input = toneBytes(256)
            val buffer = direct(input)
            buffer.position(16)
            val output = direct(ByteArray(input.size))
            output.position(8)
            val frames = eq.process(buffer, output, input.size - 16)
            assertTrue(frames > 0)
            val result = ByteArray(input.size - 16)
            output.position(8)
            output.get(result)
            assertArrayEquals(input.copyOfRange(16, input.size), result)
            // 大端拒绝
            assertEquals(
                0,
                eq.process(direct(input, ByteOrder.BIG_ENDIAN), direct(ByteArray(input.size)), input.size),
            )
            // 超 remaining 拒绝
            assertEquals(0, eq.process(direct(input), direct(ByteArray(16)), input.size))
        }
    }

    @Test
    fun losslessProbe_drainNonPositiveDoesNothing() {
        assumeTrue(NativeAudioBridge.isAvailable)
        NativeLosslessProbe(sampleRate, channels).use { probe ->
            assertTrue(probe.isReady)
            assertEquals(0, probe.drain(0))
            assertEquals(0, probe.drain(-3))
        }
    }

    @Test
    fun hires_invalidParamsDegradeWithoutThrowing() {
        // 不查 so 就构造曾直接抛 UnsatisfiedLinkError；现在优雅降级
        NativeHires(0, 0, 0).use { assertFalse(it.isReady) }
        NativeHires(44_100, 2, 44_100).use { assertFalse(it.isReady) }
        NativeHires(44_100, 9, 96_000).use { assertFalse(it.isReady) }
        if (NativeAudioBridge.isAvailable) {
            NativeHires(44_100, 2, 96_000).use { hires ->
                assertTrue(hires.isReady)
                val src = direct(toneBytes(1024))
                val dst = direct(ByteArray(8192))
                // 输出容量超过 remaining 拒绝
                assertEquals(0, hires.process(src, 1024, dst, 100_000))
                assertEquals(0, hires.maxFrames(0))
                assertEquals(0, hires.maxFrames(-1))
            }
        }
    }

    @Test
    fun audioBridge_rejectsOutOfRangeLength() {
        assumeTrue(NativeAudioBridge.isAvailable)
        val pcm = ShortArray(8) { 1000 }
        NativeAudioBridge.applyGain(pcm, pcm.size + 100, 2f)
        assertTrue(pcm.all { it == 1000.toShort() })
        NativeAudioBridge.applyGain(pcm, 8, Float.NaN)
        assertTrue(pcm.all { it == 1000.toShort() })
        assertEquals(0, NativeAudioBridge.spectrum(pcm, 100, 1, FloatArray(32)))
    }

    @Test
    fun closeRacingFeed_doesNotCrash() {
        assumeTrue(NativeAudioBridge.isAvailable)
        repeat(20) {
            val session = NativeAudioSession(sampleRate, channels)
            val input = toneBytes(256)
            val feeder = Thread {
                repeat(200) {
                    val output = direct(ByteArray(input.size))
                    session.feedBlock(direct(input), 0, input.size, output, 0, 1f, false)
                    session.setVinyl(true, Float.NaN, tube = true, noise = true, wow = true)
                    session.analyze(FloatArray(32))
                }
            }
            feeder.start()
            session.close()
            feeder.join(5_000)
            assertFalse(feeder.isAlive)
            // close 后入口安全失败，重复 close 幂等
            assertFalse(session.isReady)
            session.close()
        }
    }

    @Test
    fun lyricBridge_distinguishesEmptyAndFailure() {
        assertTrue(LyricBridge.parseResult(null) is LyricBridge.LyricParseResult.Empty)
        assertTrue(LyricBridge.parseResult("没有时间标签的文本") !is LyricBridge.LyricParseResult.Failure || !LyricBridge.isAvailable)
        if (LyricBridge.isAvailable) {
            val result = LyricBridge.parseResult("[00:01.00]第一句\n[00:03.50]第二句")
            assertTrue(result is LyricBridge.LyricParseResult.Success)
        }
    }
}
