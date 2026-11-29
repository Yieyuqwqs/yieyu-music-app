package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话式处理（C 侧 audio_session.cpp）的仪器测试。
 *
 * 这些断言只能在真机/模拟器上跑——它们验证的是 C 代码本身：
 * 环形缓冲、FFT 落点、"不碰样本"的硬保证、以及统计（静音检测）。
 */
class NativeAudioSessionTest {

    private val sampleRate = 44_100
    private val channels = 2

    private fun directBuffer(bytes: ByteArray): ByteBuffer =
        ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(bytes)
            flip()
        }

    private fun sineBytes(frames: Int, freq: Double = 1000.0, amplitude: Double = 20000.0): ByteArray {
        val shorts = ShortArray(frames * channels)
        for (frame in 0 until frames) {
            val value = (Math.sin(2.0 * Math.PI * freq * frame / sampleRate) * amplitude).toInt().toShort()
            for (channel in 0 until channels) shorts[frame * channels + channel] = value
        }
        val bytes = ByteArray(shorts.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)
        return bytes
    }

    private fun newSession() = NativeAudioSession(
        sampleRate = sampleRate,
        channels = channels,
        fftSize = NativeAudioBridge.FFT_SIZE,
        binCount = NativeAudioBridge.BIN_COUNT,
    )

    @Test
    fun sessionIsReady() {
        val session = newSession()
        assertTrue("会话创建失败（so 没加载？）", session.isReady)
        session.close()
    }

    @Test
    fun feedWithoutGain_copiesBytesExactly() {
        val session = newSession()
        try {
            val input = sineBytes(512)
            val output = ByteArray(input.size)
            val outBuffer = directBuffer(ByteArray(input.size))
            val stats = session.feed(
                input = directBuffer(input),
                inputOffset = 0,
                lengthBytes = input.size,
                output = outBuffer,
                outputOffset = 0,
                gain = 1f,
                applyGain = false,
            )
            assertNotNull("feed 应该成功", stats)
            outBuffer.position(0)
            outBuffer.get(output)
            // 这条就是"抽头绝不吃声音"的硬保证：不打开增益时逐字节一致
            assertTrue("apply_gain=0 时输出必须与输入完全一致", input.contentEquals(output))
        } finally {
            session.close()
        }
    }

    @Test
    fun feedReportsSilenceAndLevel() {
        val session = newSession()
        try {
            val silent = ByteArray(512 * channels * 2)
            val silentStats = session.feed(
                directBuffer(silent), 0, silent.size, null, 0, 1f, false,
            )!!
            assertTrue("全零输入必须被识别为静音", silentStats.silent)
            assertEquals(0f, silentStats.peak, 0.0001f)

            val loud = sineBytes(512)
            val loudStats = session.feed(
                directBuffer(loud), 0, loud.size, null, 0, 1f, false,
            )!!
            assertFalse("正弦波不该被判成静音", loudStats.silent)
            assertTrue("峰值应该报出来：${loudStats.peak}", loudStats.peak > 0.1f)
            assertTrue("RMS 应该小于峰值", loudStats.rms <= loudStats.peak)
        } finally {
            session.close()
        }
    }

    @Test
    fun analyzeAfterFeeding_peaksNearOneKilohertz() {
        val session = newSession()
        try {
            // 先喂够样本：analyze 需要至少 fft_size 帧（这里是单声道混音后的帧数）
            repeat(2) {
                val block = sineBytes(1024)
                session.feed(directBuffer(block), 0, block.size, null, 0, 1f, false)
            }
            val bins = FloatArray(NativeAudioBridge.BIN_COUNT)
            val written = session.analyze(bins)
            assertEquals(NativeAudioBridge.BIN_COUNT, written)

            var peak = 0
            for (index in 1 until written) if (bins[index] > bins[peak]) peak = index
            // 与旧接口同一套分带：44.1k/1024≈43Hz 一个 FFT bin，1kHz 落在前几根柱子里
            assertTrue("峰值 bin=$peak，期望 0..3", peak in 0..3)
            assertTrue("峰值过低：${bins[peak]}", bins[peak] > 0.4f)
        } finally {
            session.close()
        }
    }

    @Test
    fun analyzeWithoutNewData_returnsZero() {
        val session = newSession()
        try {
            repeat(2) {
                val block = sineBytes(1024)
                session.feed(directBuffer(block), 0, block.size, null, 0, 1f, false)
            }
            val bins = FloatArray(NativeAudioBridge.BIN_COUNT)
            assertTrue("第一次分析应有数据", session.analyze(bins) > 0)
            assertEquals("没有新样本时不该重复计算", 0, session.analyze(bins))
        } finally {
            session.close()
        }
    }

    @Test
    fun feedWithGain_modifiesSamples() {
        val session = newSession()
        try {
            val input = sineBytes(512, amplitude = 8000.0)
            val outBuffer = directBuffer(ByteArray(input.size))
            val stats = session.feed(
                directBuffer(input), 0, input.size, outBuffer, 0, 2f, true,
            )!!
            outBuffer.position(0)
            val output = ByteArray(input.size)
            outBuffer.get(output)
            assertFalse("开了增益就不该与输入相同", input.contentEquals(output))
            // 软限幅把 8000*2=16000 抬上去但不会削顶
            assertTrue("增益应该抬高电平：${stats.peak}", stats.peak > 0.24f)
        } finally {
            session.close()
        }
    }

    @Test
    fun closedSession_feedReturnsNull() {
        val session = newSession()
        session.close()
        val block = sineBytes(64)
        assertNull("关闭后必须返回 null 让调用方回退", session.feed(directBuffer(block), 0, block.size, null, 0, 1f, false))
    }
}
