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
    fun `loudness gain clamps and gates`() {
        // 实测 -22，目标 -16 -> 抬 6dB
        assertEquals(6f, PlaybackFeatureMath.loudnessGainDb(-22f, -16f)!!, 0.001f)
        // 实测 -6，目标 -16 -> 压 10dB
        assertEquals(-10f, PlaybackFeatureMath.loudnessGainDb(-6f, -16f)!!, 0.001f)
        // 极安静最多抬 12
        assertEquals(12f, PlaybackFeatureMath.loudnessGainDb(-40f, -16f)!!, 0.001f)
        // 静音段不动
        assertNull(PlaybackFeatureMath.loudnessGainDb(-60f, -16f))
        assertNull(PlaybackFeatureMath.loudnessGainDb(Float.NaN, -16f))
    }

    @Test
    fun `rms to db and gain never zero`() {
        assertEquals(0f, PlaybackFeatureMath.rmsToDb(1f)!!, 0.001f)
        assertEquals(-20f, PlaybackFeatureMath.rmsToDb(0.1f)!!, 0.01f)
        assertNull(PlaybackFeatureMath.rmsToDb(0f))
        assertTrue(PlaybackFeatureMath.dbToGain(-12f) > 0f)
        assertEquals(1f, PlaybackFeatureMath.dbToGain(Float.NaN), 0.0001f)
    }

    @Test
    fun `approach db steps slowly`() {
        assertEquals(0.5f, PlaybackFeatureMath.approachDb(0f, 6f, 0.5f), 0.0001f)
        assertEquals(-0.5f, PlaybackFeatureMath.approachDb(0f, -6f, 0.5f), 0.0001f)
        assertEquals(6f, PlaybackFeatureMath.approachDb(5.9f, 6f, 0.5f), 0.0001f)
    }
}
