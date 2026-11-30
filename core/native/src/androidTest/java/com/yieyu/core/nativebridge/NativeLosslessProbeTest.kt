package com.yieyu.core.nativebridge

import kotlin.math.PI
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 假无损鉴别器的仪器测试：C++ 内核（`dsp/lossless_probe.h`）+ C ABI + JNI 整条链。
 *
 * 用合成信号验证四道坎——这几条错了，界面给出的结论就是瞎猜：
 * 1. 满频段内容 → 判"大概率真无损"
 * 2. 只有 17k 以下内容 → 判"320k 档"
 * 3. 只有 11.5k 以下内容 → 判"128k 或更低"
 * 4. 只喂 0.2 秒 → **不给结论**（宁可说不知道，也不能拿几帧音频断言）
 *
 * 合成方法：在 1k~上限之间铺一串正弦（间隔 400Hz），再用汉宁窗淡入淡出避免咔哒。
 * 这样频谱是"宽带 + 硬墙"，正好对应转码截断的形态。
 */
class NativeLosslessProbeTest {

    private val sampleRate = 44_100

    /** 生成 [seconds] 秒的单声道信号：1k..limitHz 之间每 400Hz 一个正弦 */
    private fun bandLimitedNoise(seconds: Double, limitHz: Double): ShortArray {
        val frames = (sampleRate * seconds).toInt()
        // 两件事都在这里踩过（CI #451 削顶、#452 逐根截断）：
        //
        // ① 幅度必须按根数分摊。41 根 1800 的正弦叠加峰值能到 7 万，
        //    超过 Int16 上限就削顶；削顶是宽带失真，频谱被涂到奈奎斯特，
        //    "墙"根本不存在，算法再准也判不出来。
        //
        // ② 必须在 Double 里累加、最后**统一四舍五入一次**。
        //    老写法逐根 (sin * amp).toInt() 再相加，等于每根都带一个 ≤1LSB
        //    的截断误差；41 根叠起来就是几十 LSB 的谐波失真，
        //    7kHz 的三次谐波正好落在 21kHz —— 于是"17k 有墙"的样本
        //    在扫描上界依然有内容，被判成"真无损"（#452 红的直接原因）。
        val freqs = buildList {
            var f = 1000.0
            while (f <= limitHz) {
                add(f)
                f += 400.0
            }
        }
        val amplitude = min(1800.0, 12000.0 / freqs.size.coerceAtLeast(1))
        val signal = DoubleArray(frames)
        for (freq in freqs) {
            val step = 2 * PI * freq / sampleRate
            for (i in 0 until frames) signal[i] += sin(step * i) * amplitude
        }
        // 首尾各 50ms 淡入淡出，避免边界突变把频谱糊宽（同样在 Double 里做）
        val fade = min(frames / 4, sampleRate / 20)
        for (i in 0 until fade) {
            val gain = i.toDouble() / fade
            signal[i] *= gain
            signal[frames - 1 - i] *= gain
        }
        val shorts = ShortArray(frames) { signal[it].roundToInt().coerceIn(-32768, 32767).toShort() }
        return shorts
    }

    /** 跑完整条链：喂 12 秒音频、把环形缓冲抽干、取报告 */
    private fun analyze(limitHz: Double, seconds: Double = 12.0): LosslessReport {
        NativeLosslessProbe(sampleRate, 1).use { probe ->
            assertTrue("C 库没加载或创建失败", probe.isReady)
            val pcm = bandLimitedNoise(seconds, limitHz)
            // 按 4096 帧一块喂，模拟播放器的分包形态
            var offset = 0
            val chunk = 4096
            while (offset < pcm.size) {
                val size = min(chunk, pcm.size - offset)
                probe.feed(pcm.copyOfRange(offset, offset + size))
                probe.drain(min(4, size / 1024))
                offset += size
            }
            while (probe.drain(64) > 0) {
                // 把环形缓冲里剩下的帧全部做完
            }
            val report = probe.report()
            assertNotNull("报告取不到", report)
            return report!!
        }
    }

    @Test
    fun fullBand_isReportedAsLikelyLossless() {
        val report = analyze(20_000.0)
        assertTrue("满频段内容应判真无损，实际：${report.label}", report.verdict == NativeLosslessProbe.VERDICT_TRUE)
        assertTrue("截止点 ${report.cutoffHz} 应该顶到 19.5k 以上", report.cutoffHz >= 19_500.0)
        assertTrue("置信度太低：${report.confidence}", report.confidence > 0.5)
        assertTrue("分数应在 0..100：${report.score}", report.score in 0..100)
    }

    @Test
    fun cutAt17k_isReportedAs320k() {
        val report = analyze(17_000.0)
        assertTrue("17k 截断应判 320k 档，实际：${report.label}", report.verdict == NativeLosslessProbe.VERDICT_320)
        assertTrue(
            "截止点应落在 15.5k~18k，实际 ${report.cutoffHz}",
            report.cutoffHz in 15_500.0..18_000.0,
        )
        assertEquals("硬截断必须标出来", 1, report.hardEdge)
        assertTrue("硬截断的跌落深度应 ≥60dB，实际 ${report.dropDb}", report.dropDb >= 60.0)
    }

    @Test
    fun cutAt12k_isReportedAsLowQuality() {
        val report = analyze(11_500.0)
        assertTrue("12k 截断应判 128k 或更低，实际：${report.label}", report.verdict == NativeLosslessProbe.VERDICT_LOW)
        assertTrue("截止点应低于 14.5k，实际 ${report.cutoffHz}", report.cutoffHz < 14_500.0)
    }

    @Test
    fun tooLittleAudio_givesNoVerdict() {
        NativeLosslessProbe(sampleRate, 1).use { probe ->
            val pcm = bandLimitedNoise(0.2, 16_000.0)
            probe.feed(pcm)
            probe.drain(1) // 只做一帧
            val report = probe.report()
            assertNotNull(report)
            assertEquals(
                "样本不够时必须说判不了，不能给档位",
                NativeLosslessProbe.VERDICT_UNKNOWN,
                report!!.verdict,
            )
            assertTrue("不下结论时置信度必须为 0", report.confidence == 0.0)
        }
    }

    @Test
    fun reset_clearsStatistics() {
        NativeLosslessProbe(sampleRate, 1).use { probe ->
            probe.feed(bandLimitedNoise(2.0, 20_000.0))
            while (probe.drain(64) > 0) {
                // 抽干
            }
            assertTrue("先做出统计", probe.report()!!.frames > 0)
            probe.reset()
            val after = probe.report()!!
            assertEquals("reset 后必须回到零帧", 0, after.frames)
            assertEquals(NativeLosslessProbe.VERDICT_UNKNOWN, after.verdict)
        }
    }
}
