package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 假无损**接线**测试：走真实播放路径（`yieyu_process_block` → 会话内鉴别器 → poll）。
 *
 * 与 [NativeLosslessProbeTest] 的区别：那边测独立分析器，这边测"挂进会话之后还对不对"。
 * 接线错了的典型症状是：内核测试全绿，但真机上 ll 永远是 "-"——
 * 因为 feed 没接、或者 poll 没做 FFT。这两条这里都钉住。
 */
class NativeSessionLosslessTest {

    private val sampleRate = 44_100

    /** 1k~limitHz 每 400Hz 一条正弦，交错单声道，首尾 50ms 淡入淡出 */
    private fun bandLimited(seconds: Double, limitHz: Double): ByteBuffer {
        val frames = (sampleRate * seconds).toInt()
        val shorts = ShortArray(frames)
        // 幅度必须按根数分摊（2026-12-01 修：CI #451 三条仪器测试全红）
        // 41 根 1800 的正弦加起来能到 70000+，超过 Int16 的 32767 就会削顶；
        // 削顶本身是宽带失真，频谱被涂到奈奎斯特，谁都判不出"墙"。
        // 老写法每根固定 1800，限到 17k 时 41 根 → 削顶 → 被判"真无损"。
        val freqs = buildList {
            var f = 1000.0
            while (f <= limitHz) {
                add(f)
                f += 400.0
            }
        }
        val amplitude = min(1800.0, 12000.0 / freqs.size.coerceAtLeast(1))
        for (freq in freqs) {
            for (i in 0 until frames) {
                shorts[i] = (shorts[i] + (sin(2 * PI * freq * i / sampleRate) * amplitude).toInt()).toShort()
            }
        }
        val fade = min(frames / 4, sampleRate / 20)
        for (i in 0 until fade) {
            val gain = i.toDouble() / fade
            shorts[i] = (shorts[i] * gain).toInt().toShort()
            shorts[frames - 1 - i] = (shorts[frames - 1 - i] * gain).toInt().toShort()
        }
        val bytes = ByteArray(shorts.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)
        return ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(bytes)
            flip()
        }
    }

    @Test
    fun sessionPath_feedsAndReports() {
        NativeAudioSession(sampleRate, 1).use { session ->
            assertTrue("会话没建起来", session.isReady)

            val source = bandLimited(12.0, 17_000.0)
            val blockFrames = 4096
            val blockBytes = blockFrames * 2
            val output = ByteBuffer.allocateDirect(blockBytes).order(ByteOrder.LITTLE_ENDIAN)

            while (source.remaining() >= blockBytes) {
                val stats = session.feed(
                    input = source,
                    inputOffset = source.position(),
                    lengthBytes = blockBytes,
                    output = output,
                    outputOffset = 0,
                    gain = 1f,
                    applyGain = false,
                )
                assertNotNull("feed 应该成功（direct buffer + 会话就绪）", stats)
                source.position(source.position() + blockBytes)
                // 模拟 UI 每秒轮询：每次顺手补几帧 FFT
                session.pollLossless()
            }

            val report = session.pollLossless()
            assertNotNull("会话侧取不到鉴别报告：接线断了", report)
            assertTrue(
                "喂了 12 秒 17k 带限信号，必须判出 320k 档，实际：${report!!.label}",
                report.verdict == LosslessReport.VERDICT_320,
            )
            assertTrue("已统计秒数应该 > 5s，实际 ${report.seconds}", report.seconds > 5.0)
        }
    }

    @Test
    fun resetDropsStatistics() {
        NativeAudioSession(sampleRate, 1).use { session ->
            val source = bandLimited(4.0, 20_000.0)
            val blockBytes = 4096 * 2
            val output = ByteBuffer.allocateDirect(blockBytes).order(ByteOrder.LITTLE_ENDIAN)
            while (source.remaining() >= blockBytes) {
                session.feed(source, source.position(), blockBytes, output, 0, 1f, false)
                source.position(source.position() + blockBytes)
                session.pollLossless()
            }
            val before = session.pollLossless()
            assertNotNull(before)
            assertTrue("先要有统计", before!!.frames > 0)

            session.resetLossless()
            val after = session.pollLossless()
            assertNotNull(after)
            assertEquals("reset 后帧数必须归零", 0, after!!.frames)
            assertEquals(LosslessReport.VERDICT_UNKNOWN, after.verdict)
        }
    }
}
