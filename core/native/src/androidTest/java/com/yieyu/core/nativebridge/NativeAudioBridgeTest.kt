package com.yieyu.core.nativebridge

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.sin

/** 真机验证 C/C++ 原生层（P0-2b / P2-2）：不启动 App，只测 so 与 JNI */
@RunWith(AndroidJUnit4::class)
class NativeAudioBridgeTest {

    private val sampleRate = 44_100
    private val freqHz = 1_000.0

    private fun sine(size: Int = NativeAudioBridge.FFT_SIZE): ShortArray = ShortArray(size) { i ->
        (sin(2.0 * PI * freqHz * i / sampleRate) * 16_000.0).toInt().toShort()
    }

    @Test
    fun libraryIsLoaded() {
        assertTrue("so 加载失败：${NativeAudioBridge.loadError()}", NativeAudioBridge.isAvailable)
        assertTrue(
            "版本串异常：${NativeAudioBridge.version}",
            NativeAudioBridge.version.contains("yieyu-audio-engine"),
        )
    }

    @Test
    fun spectrum_fillsAllBins() {
        val bins = FloatArray(NativeAudioBridge.BIN_COUNT)
        val written = NativeAudioBridge.spectrum(sine(), NativeAudioBridge.FFT_SIZE, 1, bins)
        assertEquals(NativeAudioBridge.BIN_COUNT, written)
    }

    @Test
    fun spectrumOfSine_peaksNearOneKilohertz() {
        val bins = FloatArray(NativeAudioBridge.BIN_COUNT)
        val written = NativeAudioBridge.spectrum(sine(), NativeAudioBridge.FFT_SIZE, 1, bins)

        var peak = 0
        for (i in 1 until written) {
            if (bins[i] > bins[peak]) peak = i
        }
        // 44.1k/1024 ≈ 43Hz 一个 FFT bin，32 个 UI bin 每格约 690Hz，1kHz 应落在 index 1 附近
        assertTrue("峰值 bin=$peak，期望 0..3", peak in 0..3)
        assertTrue("峰值能量过低：${bins[peak]}", bins[peak] > 0.4f)
    }

    @Test
    fun silence_producesNoEnergy() {
        val bins = FloatArray(NativeAudioBridge.BIN_COUNT)
        val written = NativeAudioBridge.spectrum(
            ShortArray(NativeAudioBridge.FFT_SIZE),
            NativeAudioBridge.FFT_SIZE,
            1,
            bins,
        )
        val max = bins.take(written).maxOrNull() ?: 0f
        assertTrue("静音不应有能量：$max", max < 0.05f)
    }

    @Test
    fun gain_clampsToInt16Range() {
        val pcm = ShortArray(8) { 30_000 }
        NativeAudioBridge.applyGain(pcm, pcm.size, 2f)
        assertTrue("应夹到 32767", pcm.all { it == Short.MAX_VALUE })
    }

    @Test
    fun gainOfOne_isNoOp() {
        val pcm = sine(64)
        val expected = pcm.copyOf()
        NativeAudioBridge.applyGain(pcm, pcm.size, 1f)
        assertTrue("gain=1 不应改动数据", pcm.contentEquals(expected))
    }

    @Test
    fun fft_isFastEnoughForRealtime() {
        val pcm = sine()
        val bins = FloatArray(NativeAudioBridge.BIN_COUNT)
        repeat(20) { NativeAudioBridge.spectrum(pcm, pcm.size, 1, bins) }

        val iterations = 200
        val start = System.nanoTime()
        repeat(iterations) { NativeAudioBridge.spectrum(pcm, pcm.size, 1, bins) }
        val perFrameMs = (System.nanoTime() - start) / 1_000_000.0 / iterations

        println("FFT-1024 单帧平均耗时：$perFrameMs ms")
        assertTrue("单帧 ${perFrameMs}ms 超过 2ms 预算", perFrameMs < 2.0)
    }
}
