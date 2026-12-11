package com.yieyu.core.domain.model

import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NoiseMixTest {

    @Test
    fun codecRoundTripAndBadDataFallsBack() {
        val settings = NoiseMixSettings(
            enabled = true,
            kind = NoiseMixKind.RAIN,
            volume = 0.55f,
        )
        assertEquals(settings, NoiseMixCodec.decode(NoiseMixCodec.encode(settings)))
        assertEquals(NoiseMixSettings(), NoiseMixCodec.decode(null))
        assertEquals(NoiseMixSettings(), NoiseMixCodec.decode("garbage"))
        // 音量 NaN/越界清洗，不把非法值带进播放器
        val cleaned = NoiseMixCodec.decode("1;WHITE;NaN")
        assertEquals(NoiseMixSettings.DEFAULT_VOLUME, cleaned.volume, 0.001f)
        assertEquals(1f, NoiseMixCodec.decode("1;WHITE;9").volume, 0.001f)
        assertEquals(0f, NoiseMixCodec.decode("1;WHITE;-2").volume, 0.001f)
    }

    @Test
    fun synthDeterministicWithSeed_andBounded() {
        for (kind in NoiseMixKind.entries) {
            val first = NoiseSynth(kind, seed = 42L)
            val second = NoiseSynth(kind, seed = 42L)
            repeat(4_410) {
                val a = first.nextSample()
                val b = second.nextSample()
                assertEquals(a, b, 0f)
                assertTrue("$kind 样本越界：$a", a in -1f..1f)
            }
        }
    }

    @Test
    fun synthActuallySounds_rmsAboveSilence() {
        for (kind in NoiseMixKind.entries) {
            val synth = NoiseSynth(kind, seed = 7L)
            // 先热身让滤波状态稳定，再测 RMS
            repeat(44_100) { synth.nextSample() }
            var sumSquares = 0.0
            val count = 44_100
            repeat(count) {
                val sample = synth.nextSample().toDouble()
                sumSquares += sample * sample
            }
            val rms = sqrt(sumSquares / count)
            assertTrue("$kind RMS 太小，像没出声：$rms", rms > 0.01)
            assertTrue("$kind RMS 太大，会盖过音乐：$rms", rms < 0.9)
        }
    }

    @Test
    fun differentSeedsDiffer() {
        val a = NoiseSynth(NoiseMixKind.WHITE, seed = 1L)
        val b = NoiseSynth(NoiseMixKind.WHITE, seed = 2L)
        val same = (1..100).count { a.nextSample() == b.nextSample() }
        assertTrue(same < 100)
    }
}
