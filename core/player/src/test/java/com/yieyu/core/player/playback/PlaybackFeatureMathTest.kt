package com.yieyu.core.player.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackFeatureMathTest {

    @Test
    fun `pitch ratio semitones`() {
        assertEquals(1f, PlaybackFeatureMath.pitchRatio(0), 0.0001f)
        assertEquals(2f, PlaybackFeatureMath.pitchRatio(12), 0.0001f)
        assertEquals(0.5f, PlaybackFeatureMath.pitchRatio(-12), 0.0001f)
        // +1 半音约 1.0595
        assertEquals(1.0595f, PlaybackFeatureMath.pitchRatio(1), 0.001f)
        // 越界钳制
        assertEquals(2f, PlaybackFeatureMath.pitchRatio(99), 0.0001f)
    }

    @Test
    fun `fade envelopes`() {
        assertEquals(1f, PlaybackFeatureMath.fadeOutVolume(5_000, 0), 0.0001f)
        assertEquals(1f, PlaybackFeatureMath.fadeOutVolume(5_000, 4_000), 0.0001f)
        assertEquals(0f, PlaybackFeatureMath.fadeOutVolume(0, 4_000), 0.0001f)
        assertEquals(0.7071f, PlaybackFeatureMath.fadeOutVolume(2_000, 4_000), 0.001f)
        assertEquals(0f, PlaybackFeatureMath.fadeInVolume(0, 4_000), 0.0001f)
        assertEquals(1f, PlaybackFeatureMath.fadeInVolume(9_000, 4_000), 0.0001f)
        assertEquals(0.5f, PlaybackFeatureMath.fadeInVolume(1_000, 4_000), 0.001f)
    }

    @Test
    fun `loudness decision uses short term first then integrated`() {
        // 前 3 秒用 Short-term：实测 -22 目标 -16 欲抬 6，上升限速 0.5dB/s
        assertEquals(
            0.125f,
            PlaybackFeatureMath.loudnessDecisionDb(
                currentDb = 0f, integratedLufs = -10.0, shortTermLufs = -22.0,
                truePeakDbtp = -20.0, targetLufs = -16f,
                elapsedSeconds = 1.0, dtSeconds = 0.25f,
            )!!,
            0.001f,
        )
        // 3 秒后 Integrated 为主：-10 目标 -16 欲压 6，下降限速 1dB/s
        assertEquals(
            -0.25f,
            PlaybackFeatureMath.loudnessDecisionDb(
                currentDb = 0f, integratedLufs = -10.0, shortTermLufs = -22.0,
                truePeakDbtp = -20.0, targetLufs = -16f,
                elapsedSeconds = 5.0, dtSeconds = 0.25f,
            )!!,
            0.001f,
        )
    }

    @Test
    fun `loudness decision freezes in silence and dead zone`() {
        // Short-term 不过门限（静音段）冻结
        assertNull(
            PlaybackFeatureMath.loudnessDecisionDb(
                0f, -16.0, -60.0, -20.0, -16f, 10.0, 0.25f,
            ),
        )
        assertNull(
            PlaybackFeatureMath.loudnessDecisionDb(
                0f, -16.0, Double.NEGATIVE_INFINITY, -20.0, -16f, 10.0, 0.25f,
            ),
        )
        // 死区 0.3 内不动
        assertEquals(
            0f,
            PlaybackFeatureMath.loudnessDecisionDb(
                0f, -16.2, -16.2, -20.0, -16f, 10.0, 0.25f,
            )!!,
            0.001f,
        )
        // 非法输入冻结
        assertNull(
            PlaybackFeatureMath.loudnessDecisionDb(
                Float.NaN, -16.0, -16.0, -20.0, -16f, 10.0, 0.25f,
            ),
        )
        assertNull(
            PlaybackFeatureMath.loudnessDecisionDb(
                0f, -16.0, -16.0, -20.0, -16f, 10.0, 0f,
            ),
        )
    }

    @Test
    fun `loudness decision clamps and true peak ceiling`() {
        // 极安静最多抬 12（大 dt 一步到位验证钳制）
        assertEquals(
            12f,
            PlaybackFeatureMath.loudnessDecisionDb(
                0f, -40.0, -40.0, -30.0, -16f, 10.0, 100f,
            )!!,
            0.001f,
        )
        // 真峰值 -0.5dBTP：applied <= -1-(-0.5) = -0.5，哪怕欲抬增益
        assertEquals(
            -0.5f,
            PlaybackFeatureMath.loudnessDecisionDb(
                0f, -22.0, -22.0, -0.5, -16f, 10.0, 100f,
            )!!,
            0.001f,
        )
    }

    @Test
    fun `gain never zero`() {
        assertTrue(PlaybackFeatureMath.dbToGain(-12f) > 0f)
        assertEquals(1f, PlaybackFeatureMath.dbToGain(Float.NaN), 0.0001f)
        assertEquals(1f, PlaybackFeatureMath.dbToGain(Float.POSITIVE_INFINITY), 0.0001f)
    }
}
