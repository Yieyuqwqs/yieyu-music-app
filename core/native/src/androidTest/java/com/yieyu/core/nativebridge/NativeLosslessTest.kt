package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 假无损检测内核的仪器测试（C++ 四层证据，见 AUDIO-CORE.md 第八节）。
 *
 * 四类合成频谱：满频段 / 16k 硬墙（320k 风）/ 11.5k 硬墙（中低码率风）/
 * 软滚降母带，外加样本不足与 reset。
 *
 * 合成信号两条铁律（CI #451/#452 的教训）：
 * 1. 幅度按根数分摊 `min(1800, 12000/根数)`，否则叠加削顶，宽带失真
 *    把频谱涂到奈奎斯特，硬墙被自己的削顶判成真无损；
 * 2. Double 累加、最后四舍五入一次，逐根截断再相加的谐波残留
 *    （-55.7dB）正好压着判据，同样会把墙判没。
 *
 * 梳齿均为 500Hz 整数倍，1 秒块恰好整数周期，重复喂 12 块无接缝咔哒声，
 * 等效 12 秒连续信号且生成快。
 */
class NativeLosslessTest {

    private val rate = 44_100

    /** 500Hz 间隔正弦梳的 1 秒立体声块；[gain] 给每根幅度系数（0 = 墙外） */
    private fun combBlock(gain: (Double) -> Double): ByteBuffer {
        val tones = generateSequence(500.0) { it + 500.0 }
            .takeWhile { it <= 21_000.0 }
            .map { it to gain(it) }
            .filter { it.second > 0.0 }
            .toList()
        val perTone = min(1800.0, 12_000.0 / tones.size)
        val shorts = ShortArray(rate * 2)
        var peak = 0.0
        for (i in 0 until rate) {
            var acc = 0.0 // Double 累加，最后只四舍五入一次
            for ((freq, g) in tones) {
                acc += sin(2.0 * Math.PI * freq * i / rate) * perTone * g
            }
            if (kotlin.math.abs(acc) > peak) peak = kotlin.math.abs(acc)
            val v = acc.roundToInt().toShort()
            shorts[i * 2] = v
            shorts[i * 2 + 1] = v
        }
        assertTrue("合成信号削顶了（峰值 $peak），测试本身不可信", peak < 32_767.0)
        val bytes = ByteArray(shorts.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)
        return ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(bytes)
            flip()
        }
    }

    private fun feedSeconds(detector: NativeLossless, block: ByteBuffer, seconds: Int) {
        repeat(seconds) {
            block.position(0)
            assertEquals(rate, detector.feed(block, rate, channels = 2))
        }
    }

    @Test
    fun fullBand_isLikelyLossless() {
        NativeLossless(rate).use { detector ->
            assertTrue("内核没建起来", detector.isReady)
            feedSeconds(detector, combBlock { f -> if (f <= 20_500.0) 1.0 else 0.0 }, 12)
            val report = detector.report()
            assertEquals(NativeLossless.Verdict.LIKELY_LOSSLESS, report.verdict)
            assertTrue("截止 ${report.cutoffHz} 应 ≥19.5k", report.cutoffHz >= 19_500f)
            assertTrue("置信 ${report.confidence} 应 ≥90", report.confidence >= 90)
        }
    }

    @Test
    fun wall16k_isSuspect320k() {
        NativeLossless(rate).use { detector ->
            feedSeconds(detector, combBlock { f -> if (f < 16_000.0) 1.0 else 0.0 }, 12)
            val report = detector.report()
            assertEquals(NativeLossless.Verdict.SUSPECT_320K, report.verdict)
            assertTrue(
                "截止 ${report.cutoffHz} 离 16k 太远",
                kotlin.math.abs(report.cutoffHz - 16_000f) <= 1_000f,
            )
            assertTrue("跌落 ${report.dropDb} 应 ≥60dB（硬截断）", report.dropDb >= 60f)
        }
    }

    @Test
    fun wall11k5_isSuspectMidLow() {
        NativeLossless(rate).use { detector ->
            feedSeconds(detector, combBlock { f -> if (f < 11_500.0) 1.0 else 0.0 }, 12)
            val report = detector.report()
            assertEquals(NativeLossless.Verdict.SUSPECT_MID_LOW, report.verdict)
            assertTrue(
                "截止 ${report.cutoffHz} 离 11.5k 太远",
                kotlin.math.abs(report.cutoffHz - 11_500f) <= 1_000f,
            )
            assertTrue("跌落 ${report.dropDb} 应 ≥60dB（硬截断）", report.dropDb >= 60f)
        }
    }

    @Test
    fun softRolloff_isNaturalDecay() {
        NativeLossless(rate).use { detector ->
            feedSeconds(
                detector,
                combBlock { f -> 1.0 / (1.0 + exp((f - 11_500.0) / 2_200.0)) },
                12,
            )
            val report = detector.report()
            assertEquals(NativeLossless.Verdict.NATURAL_DECAY, report.verdict)
            assertTrue("跌落 ${report.dropDb} 应 <40dB（自然衰减）", report.dropDb < 40f)
            assertTrue("判不了不该给高置信：${report.confidence}", report.confidence <= 40)
        }
    }

    @Test
    fun insufficientSamples_isUnknown() {
        NativeLossless(rate).use { detector ->
            feedSeconds(detector, combBlock { f -> if (f <= 20_500.0) 1.0 else 0.0 }, 2)
            val report = detector.report()
            assertEquals(NativeLossless.Verdict.UNKNOWN, report.verdict)
            assertEquals(0f, report.cutoffHz)
            assertTrue("已分析 ${report.analyzedSeconds}s 应约 2s", report.analyzedSeconds in 1.9f..2.1f)
        }
    }

    @Test
    fun reset_clearsAccumulation() {
        NativeLossless(rate).use { detector ->
            feedSeconds(detector, combBlock { f -> if (f < 16_000.0) 1.0 else 0.0 }, 12)
            assertEquals(NativeLossless.Verdict.SUSPECT_320K, detector.report().verdict)
            assertTrue(detector.reset())
            val cleared = detector.report()
            assertEquals(NativeLossless.Verdict.UNKNOWN, cleared.verdict)
            assertEquals(0f, cleared.analyzedSeconds)
            // reset 后喂满频段应判真无损，证明上一首的墙没残留
            feedSeconds(detector, combBlock { f -> if (f <= 20_500.0) 1.0 else 0.0 }, 12)
            assertEquals(NativeLossless.Verdict.LIKELY_LOSSLESS, detector.report().verdict)
        }
    }
}
