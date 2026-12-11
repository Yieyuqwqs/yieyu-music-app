package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BPM + 调性检测的仪器测试：验证 C++ 内核 + C ABI + JNI 整条链路。
 * 算法数值本身由主机测试 tempo_key_host_test.cpp 覆盖（合成节拍/音阶），
 * 这里只验真机 so 能加载、feed/snapshot/pulse 通路通、未知语义不串。
 */
class NativeTempoKeyTest {

    private val sampleRate = 44_100
    private val channels = 2

    /** 120 BPM 底鼓脉冲串（与主机测试同形） */
    private fun beatBytes(bpm: Double, seconds: Double): ByteArray {
        val frames = (sampleRate * seconds).toInt()
        val mono = FloatArray(frames)
        var t = 0.0
        val beat = 60.0 / bpm
        while (t < seconds) {
            val strong = (t / beat) % 1.0 < 0.01
            val amp = if (strong) 0.9 else 0.32
            val start = (t * sampleRate).toInt()
            val len = (0.18 * sampleRate).toInt()
            for (i in 0 until len) {
                if (start + i >= frames) break
                val tt = i.toDouble() / sampleRate
                mono[start + i] += (amp * sin(2.0 * PI * 120.0 * tt) *
                    exp(-tt * 22.0)).toFloat()
                mono[start + i] += (amp * 0.4 * sin(2.0 * PI * 2500.0 * tt) *
                    exp(-tt * 160.0)).toFloat()
            }
            t += beat / 2.0
        }
        val shorts = ShortArray(frames * channels)
        for (frame in 0 until frames) {
            val sample = (mono[frame].coerceIn(-1f, 1f) * 30000f).toInt().toShort()
            for (channel in 0 until channels) {
                shorts[frame * channels + channel] = sample
            }
        }
        val bytes = ByteArray(shorts.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer().put(shorts)
        return bytes
    }

    private fun feedAll(core: NativeTempoKey, bytes: ByteArray) {
        val buffer = ByteBuffer.allocateDirect(bytes.size)
            .order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(bytes)
        buffer.flip()
        var offset = 0
        val chunk = 8192
        while (offset < bytes.size) {
            val length = minOf(chunk, bytes.size - offset)
            val consumed = core.feed(buffer, offset, length)
            assertTrue("feed 应消费整块", consumed > 0)
            offset += length
        }
    }

    @Test
    fun beat120_bpmDetectedAndPulseAlive() {
        NativeTempoKey(sampleRate, channels).use { core ->
            assertTrue("native 内核应就绪", core.isReady)
            feedAll(core, beatBytes(120.0, 20.0))
            val snap = core.snapshot()
            assertEquals(120f, snap.bpm, 4f)
            assertTrue(snap.bpmConfidence > 0.3f)
            assertTrue(snap.onsetCount > 10)
            assertTrue(core.beatPulse() >= 0f)
        }
    }

    @Test
    fun chordChroma_cMajorTopPcsAndSilenceDecays() {
        // C 和弦（C4/E4/G4 + 泛音）2s：短时色度前三应是 C/E/G 音级
        val frames = sampleRate * 2
        val shorts = ShortArray(frames * channels)
        val freqs = listOf(261.63, 329.63, 392.0)
        for (frame in 0 until frames) {
            var v = 0.0
            for (f in freqs) {
                v += sin(2.0 * PI * f * frame / sampleRate)
                v += 0.5 * sin(2.0 * PI * f * 2 * frame / sampleRate)
                v += 0.25 * sin(2.0 * PI * f * 3 * frame / sampleRate)
            }
            val sample = (v * 0.16 * 30000).toInt()
                .coerceIn(-32768, 32767).toShort()
            for (channel in 0 until channels) {
                shorts[frame * channels + channel] = sample
            }
        }
        val bytes = ByteArray(shorts.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer().put(shorts)
        NativeTempoKey(sampleRate, channels).use { core ->
            feedAll(core, bytes)
            val chroma = core.chromaSnapshot()
            assertTrue("短时色度应可用", chroma != null && chroma.size == 12)
            val top3 = chroma!!.indices
                .sortedByDescending { chroma[it] }.take(3).toSet()
            assertEquals(setOf(0, 4, 7), top3)
            // 静音 3s 后能量衰减到近零（不拿旧和弦冒充）
            val energyBefore = chroma.sum()
            feedAll(core, ByteArray(sampleRate * channels * 2 * 3))
            val after = core.chromaSnapshot()!!
            assertTrue(after.sum() < energyBefore * 0.05f)
        }
    }

    @Test
    fun silence_unknownAndResetClears() {
        NativeTempoKey(sampleRate, channels).use { core ->
            feedAll(core, ByteArray(sampleRate * channels * 2 * 15))
            val snap = core.snapshot()
            assertEquals(0f, snap.bpm, 0f)
            assertEquals(-1, snap.keyPc)

            feedAll(core, beatBytes(120.0, 20.0))
            assertTrue(core.snapshot().hasBpm)
            core.reset()
            val afterReset = core.snapshot()
            assertEquals(0f, afterReset.bpm, 0f)
            assertEquals(-1, afterReset.keyPc)
        }
    }
}
