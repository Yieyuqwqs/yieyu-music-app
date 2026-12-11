package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 波形 + 静音内核的仪器测试（C++ 内核 + C ABI + JNI 整条链路）。
 * 数值细节（乱序一致性、门限、阈值）在主机 g++ 测试里已覆盖，
 * 这里验证的是：句柄能建、DirectByteBuffer 通路对、未知/已知语义不串。
 *
 * 合成信号：8kHz 立体声 10 秒，首 1.2s 静音、尾 1.5s 静音，
 * 中段恒定幅度 16384（峰值应为 0.5）。
 */
class NativeWaveformTest {

    private val sampleRate = 8_000
    private val channels = 2
    private val totalFrames = 80_000L
    private val headSilenceEnd = 9_600L
    private val tailSilenceStart = 68_000L

    private fun signalBuffer(beginFrame: Long, endFrame: Long): ByteBuffer {
        val frames = (endFrame - beginFrame).toInt()
        val buffer = ByteBuffer.allocateDirect(frames * channels * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
        for (frame in beginFrame until endFrame) {
            val amp: Short = if (frame in headSilenceEnd until tailSilenceStart) {
                16_384
            } else {
                0
            }
            buffer.putShort(amp)
            buffer.putShort((amp / 2).toShort())
        }
        buffer.flip()
        return buffer
    }

    private fun feedWave(wave: NativeWaveform, begin: Long, end: Long) {
        val buffer = signalBuffer(begin, end)
        val accepted = wave.feed(buffer, 0, buffer.remaining(), begin)
        assertEquals((end - begin).toInt(), accepted)
    }

    private fun feedSilence(silence: NativeSilence, begin: Long, end: Long) {
        val buffer = signalBuffer(begin, end)
        val accepted = silence.feed(buffer, 0, buffer.remaining(), begin)
        assertEquals((end - begin).toInt(), accepted)
    }

    @Test
    fun waveform_partialFeed_unknownBucketsStayUnknown() {
        val wave = NativeWaveform(totalFrames, bucketCount = 10, channels = channels)
        try {
            assertTrue("波形会话创建失败", wave.isReady)
            // 只喂首尾各 20%（乱序：先尾后首），中间 60% 应为未知
            feedWave(wave, 64_000, totalFrames)
            feedWave(wave, 0, 16_000)
            val snapshot = wave.snapshot()
            assertTrue(snapshot != null)
            snapshot!!
            assertEquals(0.4f, snapshot.coverage, 0.001f)
            // 桶 0 全静音（测过的真 0），桶 1 含内容起点（峰值 0.5）
            assertEquals(0f, snapshot.peaks[0], 0.001f)
            assertEquals(0.5f, snapshot.peaks[1], 0.001f)
            for (bucket in 2..7) {
                assertEquals(
                    "未播放桶 $bucket 必须是未知而非 0",
                    NativeWaveform.UNKNOWN_PEAK,
                    snapshot.peaks[bucket],
                    0f,
                )
                assertEquals(0f, snapshot.bucketCoverage[bucket], 0f)
            }
            // 重复喂同一段不刷高覆盖率
            feedWave(wave, 0, 16_000)
            assertEquals(0.4f, wave.snapshot()!!.coverage, 0.001f)
        } finally {
            wave.close()
        }
    }

    @Test
    fun waveform_fullFeed_exactPeaksAndCoverage() {
        val wave = NativeWaveform.fromDuration(
            durationMs = 10_000,
            sampleRate = sampleRate,
            bucketCount = 10,
            channels = channels,
        )
        try {
            assertTrue(wave.isReady)
            assertEquals(totalFrames, wave.totalFrames)
            var begin = 0L
            while (begin < totalFrames) {
                val end = minOf(totalFrames, begin + 4_096)
                feedWave(wave, begin, end)
                begin = end
            }
            val snapshot = wave.snapshot()!!
            assertEquals(1f, snapshot.coverage, 0.001f)
            assertEquals(0f, snapshot.peaks[0], 0.001f)
            assertEquals(0.5f, snapshot.peaks[5], 0.001f)
            assertEquals(0f, snapshot.peaks[9], 0.001f)
        } finally {
            wave.close()
        }
    }

    @Test
    fun silence_boundariesWithinWindow_unknownUntilEdgesFed() {
        val silence = NativeSilence(
            totalFrames = totalFrames,
            sampleRate = sampleRate,
            channels = channels,
            minSilenceMs = 500,
        )
        try {
            assertTrue("静音会话创建失败", silence.isReady)
            // 先喂中间（模拟 seek 落点）：两头都未知
            feedSilence(silence, 32_000, 48_000)
            var result = silence.snapshot()!!
            assertNull(result.headSilenceEndFrame)
            assertNull(result.tailSilenceStartFrame)

            feedSilence(silence, 0, 32_000)
            feedSilence(silence, 48_000, totalFrames)
            result = silence.snapshot()!!
            val windowFrames = sampleRate / 100L // 10ms 窗
            assertEquals(1f, result.coverage, 0.001f)
            val head = result.headSilenceEndFrame!!
            val tail = result.tailSilenceStartFrame!!
            assertTrue("head=$head 应在真值 $headSilenceEnd 的一个窗内",
                abs(head - headSilenceEnd) <= windowFrames)
            assertTrue("head 不得剪进内容", head <= headSilenceEnd)
            assertTrue("tail=$tail 应在真值 $tailSilenceStart 的一个窗内",
                abs(tail - tailSilenceStart) <= windowFrames)
            assertTrue("tail 不得剪进内容", tail >= tailSilenceStart)
        } finally {
            silence.close()
        }
    }
}
