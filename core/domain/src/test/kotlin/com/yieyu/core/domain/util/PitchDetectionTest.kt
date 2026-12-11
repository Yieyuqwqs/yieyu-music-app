package com.yieyu.core.domain.util

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PitchDetectionTest {

    private fun tone(
        hz: Float,
        sampleRate: Int = 44_100,
        frames: Int = 2048,
        harmonics: List<Float> = listOf(1f),
        amplitude: Float = 0.3f,
    ): FloatArray = FloatArray(frames) { n ->
        var v = 0f
        harmonics.forEachIndexed { i, amp ->
            v += amp * sin(2.0 * PI * hz * (i + 1) * n / sampleRate).toFloat()
        }
        v * amplitude
    }

    @Test
    fun detect_pureTones_accurateWithinFewCents() {
        for (hz in listOf(98f, 110f, 220f, 440f, 523.25f, 659.25f)) {
            val frame = PitchDetection.detect(tone(hz), 44_100)
            assertNotNull("hz=$hz 应测出音高", frame.hz)
            val cents = kotlin.math.abs(
                1200f * kotlin.math.log2(frame.hz!! / hz),
            )
            assertTrue("hz=$hz 偏差 $cents 音分过大", cents < 15f)
        }
    }

    @Test
    fun detect_harmonicVoice_noOctaveError() {
        // 人声式谐波：基频最强 + 泛音衰减，不应测成低/高八度
        val frame = PitchDetection.detect(
            tone(220f, harmonics = listOf(1f, 0.5f, 0.25f, 0.12f)),
            44_100,
        )
        assertNotNull(frame.hz)
        assertEquals(220f, frame.hz!!, 4f)
        assertEquals("A3", frame.noteName)
    }

    @Test
    fun detect_silenceAndNoise_noPitchInvented() {
        assertNull(PitchDetection.detect(FloatArray(2048), 44_100).hz)
        val random = kotlin.random.Random(42)
        val noise = FloatArray(2048) { random.nextFloat() * 0.6f - 0.3f }
        assertNull(PitchDetection.detect(noise, 44_100).hz)
    }

    @Test
    fun noteNameAndCents() {
        val sharp = PitchDetection.PitchFrame(
            hz = PitchDetection.midiToHz(69.3f),
            clarity = 0.9f,
            rms = 0.2f,
        )
        assertEquals("A4", sharp.noteName)
        assertEquals(30f, sharp.centsOff!!, 1f)
    }

    @Test
    fun scorer_inTuneStable_highScore() {
        val scorer = SingingScorer()
        repeat(120) { i ->
            scorer.add(
                PitchDetection.PitchFrame(440f, 0.95f, 0.2f),
                i * 0.023f,
            )
        }
        val result = scorer.result()
        assertNotNull(result.totalScore)
        assertTrue("总分应高，实际 ${result.totalScore}", result.totalScore!! >= 90)
        assertEquals(1f, result.voicedRatio, 0.01f)
    }

    @Test
    fun scorer_offPitch_lowerScoreAndCentsReported() {
        val scorer = SingingScorer()
        // 整体偏高 40 音分
        val hz = PitchDetection.midiToHz(69.4f)
        repeat(120) { i ->
            scorer.add(PitchDetection.PitchFrame(hz, 0.95f, 0.2f), i * 0.023f)
        }
        val result = scorer.result()
        assertNotNull(result.totalScore)
        assertTrue("跑调分应明显低，实际 ${result.totalScore}", result.totalScore!! < 55)
        assertEquals(40f, result.meanCentsOff!!, 2f)
    }

    @Test
    fun scorer_tooFewVoicedFrames_noScoreInvented() {
        val scorer = SingingScorer()
        repeat(10) { i ->
            scorer.add(PitchDetection.PitchFrame(440f, 0.95f, 0.2f), i * 0.023f)
        }
        repeat(100) { i ->
            scorer.add(
                PitchDetection.PitchFrame(null, 0f, 0f),
                0.3f + i * 0.023f,
            )
        }
        val result = scorer.result()
        assertNull(result.totalScore)
        assertTrue(result.voicedRatio < 0.2f)
    }

    @Test
    fun scorer_curveCapped_memoryBounded() {
        val scorer = SingingScorer()
        repeat(10_000) { i ->
            scorer.add(PitchDetection.PitchFrame(440f, 0.95f, 0.2f), i * 0.023f)
        }
        assertTrue(scorer.result().curve.size <= SingingScorer.MAX_CURVE_POINTS)
    }
}
