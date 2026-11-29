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


    // ---- 第 8 轮新增：C/C++ 接入后的回归 ----

    @Test
    fun lrc_parsesTimesAndText() {
        val lines = LyricBridge.parse("[00:01.00]第一句\n[00:03.50]第二句")
        assertEquals(2, lines.size)
        assertEquals(1_000L, lines[0].first)
        assertEquals("第一句", lines[0].second)
        assertEquals(3_500L, lines[1].first)
    }

    @Test
    fun lrc_appliesOffsetTag() {
        // 网易云常见 [offset:-500]：整首提前 500ms
        val lines = LyricBridge.parse("[offset:-500]\n[00:02.00]这句应落在 1500ms")
        assertEquals(1, lines.size)
        assertEquals(1_500L, lines[0].first)
    }

    @Test
    fun lrc_handlesMultipleTimestampsOnOneLine() {
        val lines = LyricBridge.parse("[00:01.00][00:05.00]重复副歌")
        assertEquals(2, lines.size)
        assertEquals(1_000L, lines[0].first)
        assertEquals(5_000L, lines[1].first)
        assertEquals("重复副歌", lines[0].second)
    }

    // ---------- Steam Audio ----------

    @Test
    fun steamAudio_linkStatusIsHonest() {
        if (NativeAudioBridge.phononAvailable) {
            assertTrue("链接了却没有版本号", NativeAudioBridge.phononVersion > 0)
            assertEquals(
                "链接成功却建不起上下文：符号或 ABI 有问题",
                1,
                NativeAudioBridge.phononSmoke(),
            )
        } else {
            assertEquals(
                "没链接时必须如实返回 0，不能假装能用",
                0,
                NativeAudioBridge.phononSmoke(),
            )
        }
    }

    // ---------- 逐字歌词（yrc）----------
    //
    // 这几个用例只能在仪器测试里跑：解析逻辑在 C 里，纯 JVM 测不到。
    // CI 的 native job 会在 x86_64 模拟器上执行它们。

    @Test
    fun yrc_parsesWordTimings() {
        val words = LyricBridge.parseYrc("[0,10250](0,1700,0)作(1700,1700,0)词")
        assertEquals(2, words.size)
        assertEquals(0L, words[0].lineStartMs)
        // 每个字块都带整行文本，Kotlin 侧不用再拼
        assertEquals("作词", words[0].lineText)
        assertEquals("作", words[0].wordText)
        assertEquals(0L, words[0].wordStartMs)
        assertEquals(1700L, words[0].wordDurationMs)
        assertEquals("词", words[1].wordText)
        assertEquals(1700L, words[1].wordStartMs)
    }

    @Test
    fun yrc_skipsJsonMetadataLines() {
        val raw = "{\"t\":-250,\"c\":[{\"tx\":\"制作人: \"}]}\n[500,2000](500,1000,0)第一(1500,1000,0)句"
        val words = LyricBridge.parseYrc(raw)
        // 元信息行必须被跳过，否则歌词列表第一条会变成 "制作人: "
        assertEquals(2, words.size)
        assertEquals("第一句", words[0].lineText)
        assertEquals(500L, words[0].lineStartMs)
    }

    @Test
    fun yrc_fallsBackToLineTimingWhenNoWordTags() {
        val words = LyricBridge.parseYrc("[1000,3000]没有时间标签的一句")
        assertEquals(1, words.size)
        assertEquals(1000L, words[0].wordStartMs)
        // 没有逐字时长就记 0，UI 会按剩余时长平均分，而不是瞬间跳完
        assertEquals(0L, words[0].wordDurationMs)
        assertEquals("没有时间标签的一句", words[0].wordText)
    }

    @Test
    fun gainSoft_doesNotClipToSquareWave() {
        // gain=2 对 30000 是 1.83 倍满量程，任何限幅器都会饱和到顶；
        // 这里用 1.2 倍，验证「软限幅比硬限幅温和」这件事
        val soft = ShortArray(16) { 30_000 }
        NativeAudioBridge.applyGainSoft(soft, soft.size, 1.2f)

        val hard = ShortArray(16) { 30_000 }
        NativeAudioBridge.applyGain(hard, hard.size, 1.2f)

        assertTrue("软限幅应抬高音量：${soft[0]}", soft[0] > 30_000)
        assertTrue("软限幅不该顶到满量程：${soft[0]}", soft[0] < Short.MAX_VALUE.toInt())
        assertTrue("软限幅应比硬限幅温和：soft=${soft[0]} hard=${hard[0]}", soft[0] < hard[0])
    }

    @Test
    fun gainSoft_saturatesInsteadOfOverflowing() {
        // 极端驱动：可以饱和到 32767，但绝不能回绕/溢出
        val pcm = ShortArray(8) { 30_000 }
        NativeAudioBridge.applyGainSoft(pcm, pcm.size, 50f)
        assertTrue("不应溢出成负数：${pcm[0]}", pcm[0] > 0)
        assertTrue("应被限制在 int16 范围内", pcm.all { it <= Short.MAX_VALUE })
    }

    @Test
    fun spectrum_isDeterministic() {
        val pcm = sine()
        val a = FloatArray(NativeAudioBridge.BIN_COUNT)
        val b = FloatArray(NativeAudioBridge.BIN_COUNT)
        NativeAudioBridge.spectrum(pcm, pcm.size, 1, a)
        NativeAudioBridge.spectrum(pcm, pcm.size, 1, b)
        assertTrue("同样的输入必须得到同样的频谱", a.contentEquals(b))
    }

    @Test
    fun spectrum_survivesConcurrentCallsFromTwoThreads() {
        // 旧实现用全局缓冲，两个线程同时算会互相踩；现在改成 thread_local
        val pcm = sine()
        val bins1 = FloatArray(NativeAudioBridge.BIN_COUNT)
        val bins2 = FloatArray(NativeAudioBridge.BIN_COUNT)
        val t1 = Thread { repeat(50) { NativeAudioBridge.spectrum(pcm, pcm.size, 1, bins1) } }
        val t2 = Thread { repeat(50) { NativeAudioBridge.spectrum(pcm, pcm.size, 2, bins2) } }
        t1.start(); t2.start(); t1.join(); t2.join()
        val max = bins1.maxOrNull() ?: 0f
        assertTrue("并发调用后频谱异常：$max", max > 0.3f)
    }
}
