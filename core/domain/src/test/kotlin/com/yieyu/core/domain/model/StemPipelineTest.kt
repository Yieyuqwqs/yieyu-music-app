package com.yieyu.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StemPipelineTest {

    // STFT 定版口径（2026-12-14）：n_fft 4096、hop 1024、Hann、center=false，
    // 模型只吃前 1024 个 bin，掩码补零回 2049 个 bin 再 ISTFT。
    @Test
    fun stftConstantsMatchFinalisedParameters() {
        assertEquals(44_100, StemPipeline.SAMPLE_RATE)
        assertEquals(4_096, StemPipeline.N_FFT)
        assertEquals(1_024, StemPipeline.HOP)
        assertEquals(1_024, StemPipeline.BINS_KEPT)
        assertEquals(2_049, StemPipeline.BINS_FULL)
        assertEquals(1_025, StemPipeline.BINS_PADDED)
        assertEquals(512, StemPipeline.CHUNK_FRAMES)
        assertEquals(64, StemPipeline.OVERLAP_FRAMES)
        // 512 帧 × hop 1024 ÷ 44100 ≈ 11.9s 一块
        assertEquals(11.889f, StemPipeline.chunkSeconds, 0.001f)
    }

    @Test
    fun frameCountFollowsCenterFalse() {
        assertEquals(0, StemPipeline.frameCount(0))
        assertEquals(0, StemPipeline.frameCount(4_095))
        assertEquals(1, StemPipeline.frameCount(4_096))
        assertEquals(1, StemPipeline.frameCount(5_119))
        assertEquals(2, StemPipeline.frameCount(5_120))
        // 《起风了》官方测试片段 1,151,115 采样 → 1121 帧（云端实测同口径）
        assertEquals(1_121, StemPipeline.frameCount(1_151_115))
    }

    @Test
    fun keptBinsAreFirst1024Of2049() {
        assertTrue(StemPipeline.isKeptBin(0))
        assertTrue(StemPipeline.isKeptBin(1_023))
        assertFalse(StemPipeline.isKeptBin(1_024))
        assertFalse(StemPipeline.isKeptBin(2_048))
        assertFalse(StemPipeline.isKeptBin(-1))
    }

    @Test
    fun chunkPlanHandlesShortExactAndTailLengths() {
        assertTrue(StemPipeline.chunkPlan(0).isEmpty())
        assertEquals(
            listOf(StemPipeline.Chunk(0, 1)),
            StemPipeline.chunkPlan(1),
        )
        assertEquals(
            listOf(StemPipeline.Chunk(0, 512)),
            StemPipeline.chunkPlan(512),
        )
        assertEquals(
            listOf(StemPipeline.Chunk(0, 512), StemPipeline.Chunk(448, 65)),
            StemPipeline.chunkPlan(513),
        )
        assertEquals(
            listOf(StemPipeline.Chunk(0, 512), StemPipeline.Chunk(448, 512)),
            StemPipeline.chunkPlan(960),
        )
        assertEquals(
            StemPipeline.Chunk(896, 65),
            StemPipeline.chunkPlan(961).last(),
        )
    }

    @Test
    fun chunkPlanCoversEveryFrameWith64FrameOverlap() {
        val total = 5_000
        val plan = StemPipeline.chunkPlan(total)
        assertEquals(0, plan.first().startFrame)
        assertEquals(total, plan.last().startFrame + plan.last().frameCount)
        plan.zipWithNext().forEach { (prev, next) ->
            assertEquals(448, next.startFrame - prev.startFrame)
            assertEquals(
                StemPipeline.OVERLAP_FRAMES,
                prev.startFrame + prev.frameCount - next.startFrame,
            )
        }
        val covered = BooleanArray(total)
        plan.forEach { chunk ->
            for (frame in chunk.startFrame until chunk.startFrame + chunk.frameCount) {
                covered[frame] = true
            }
        }
        assertTrue(covered.all { it })
    }

    @Test
    fun crossfadeWeightsAreComplementaryAndMonotonic() {
        var previous = -1f
        for (i in 0 until StemPipeline.OVERLAP_FRAMES) {
            val fadeIn = StemPipeline.fadeInWeight(i)
            assertEquals(1f, fadeIn + StemPipeline.fadeOutWeight(i), 0.000001f)
            assertTrue(fadeIn > previous)
            previous = fadeIn
        }
        assertTrue(StemPipeline.fadeInWeight(0) < 0.01f)
        assertTrue(StemPipeline.fadeInWeight(63) > 0.99f)
        assertEquals(
            StemPipeline.fadeInWeight(0),
            StemPipeline.fadeInWeight(-5),
            0f,
        )
        assertEquals(
            StemPipeline.fadeInWeight(63),
            StemPipeline.fadeInWeight(999),
            0f,
        )
    }

    // 云端实测尖峰峰值 463（伴奏轨）：限幅后必须压到 ≤1，守卫钉死。
    @Test
    fun hardLimiterPinsSpike463ToOne() {
        assertEquals(1f, StemPipeline.limitSample(463f), 0f)
        assertEquals(-1f, StemPipeline.limitSample(-463f), 0f)
        assertEquals(0.5f, StemPipeline.limitSample(0.5f), 0f)
        assertEquals(1f, StemPipeline.limitSample(Float.POSITIVE_INFINITY), 0f)
        assertEquals(0f, StemPipeline.limitSample(Float.NaN), 0f)
    }

    @Test
    fun softLimiterPinsSpike463BelowOne() {
        assertTrue(StemPipeline.softLimitSample(463f) <= 1f)
        assertTrue(StemPipeline.softLimitSample(463f) > 0.99f)
        assertTrue(StemPipeline.softLimitSample(-463f) >= -1f)
        assertEquals(0f, StemPipeline.softLimitSample(0f), 0f)
        assertEquals(0.4621f, StemPipeline.softLimitSample(0.5f), 0.001f)
        assertTrue(StemPipeline.softLimitSample(0.2f) < StemPipeline.softLimitSample(0.5f))
        assertTrue(StemPipeline.softLimitSample(0.5f) < StemPipeline.softLimitSample(2f))
        assertEquals(0f, StemPipeline.softLimitSample(Float.NaN), 0f)
    }

    @Test
    fun wienerMaskSplitsBySquaredMagnitude() {
        assertEquals(0.36f, StemPipeline.wienerMask(3f, 4f), 0.000001f)
        assertEquals(0.64f, StemPipeline.wienerMask(4f, 3f), 0.000001f)
        assertEquals(
            1f,
            StemPipeline.wienerMask(3f, 4f) + StemPipeline.wienerMask(4f, 3f),
            0.000001f,
        )
        assertEquals(0.5f, StemPipeline.wienerMask(0f, 0f), 0f)
        assertEquals(1f, StemPipeline.wienerMask(1f, 0f), 0.000001f)
        assertEquals(0f, StemPipeline.wienerMask(0f, 1f), 0.000001f)
        assertEquals(0f, StemPipeline.wienerMask(-3f, 4f), 0.000001f)
        assertEquals(0f, StemPipeline.wienerMask(Float.NaN, 1f), 0.000001f)
    }
}
