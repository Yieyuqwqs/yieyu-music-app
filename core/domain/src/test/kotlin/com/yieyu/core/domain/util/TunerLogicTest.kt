package com.yieyu.core.domain.util

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TunerLogicTest {

    @Test
    fun reading_a440_isA4InTune() {
        val reading = TunerLogic.reading(440f)
        assertNotNull(reading)
        assertEquals("A4", reading!!.noteName)
        assertEquals(0f, reading.cents, 0.5f)
        assertTrue(reading.inTune)
    }

    @Test
    fun reading_sharpAndFlat_centsSign() {
        // A4 +25 音分 ≈ 446.4Hz
        val sharp = TunerLogic.reading(446.4f)!!
        assertTrue("偏高音分应为正：${sharp.cents}", sharp.cents in 20f..30f)
        val flat = TunerLogic.reading(433.7f)!!
        assertTrue("偏低音分应为负：${flat.cents}", flat.cents in -30f..-20f)
    }

    @Test
    fun reading_customA4_shiftsTarget() {
        val reading = TunerLogic.reading(442f, a4Hz = 442f)!!
        assertEquals("A4", reading.noteName)
        assertEquals(0f, reading.cents, 0.5f)
    }

    @Test
    fun reading_noPitch_null() {
        assertNull(TunerLogic.reading(0f))
        assertNull(TunerLogic.reading(-10f))
    }

    @Test
    fun guitarStrings_standardFrequencies() {
        val guitar = TunerLogic.INSTRUMENTS.first { it.label.contains("吉他") }
        val expected = listOf(82.41f, 110f, 146.83f, 196f, 246.94f, 329.63f)
        guitar.strings.forEachIndexed { i, string ->
            assertEquals(
                "${string.label} 频率",
                expected[i],
                string.hz(),
                0.1f,
            )
        }
    }

    @Test
    fun nearestString_recognizesAndRejectsFar() {
        val guitar = TunerLogic.INSTRUMENTS.first { it.label.contains("吉他") }
        // 83Hz 接近 6 弦 E2
        assertEquals("6弦 E2", TunerLogic.nearestString(guitar, 83f)?.label)
        // 1000Hz 离所有吉他弦都远，不认
        assertNull(TunerLogic.nearestString(guitar, 1000f))
    }

    @Test
    fun accentMask_sixEight_twoAccents() {
        assertEquals(0b001001, TunerLogic.accentMask(6))
        assertEquals(1, TunerLogic.accentMask(4))
        assertEquals(1, TunerLogic.accentMask(3))
    }

    @Test
    fun tapTempo_medianIntervals() {
        // 500ms 间隔 = 120 BPM
        val bpm = TunerLogic.tapTempoBpm(listOf(0L, 500L, 1000L, 1500L))
        assertNotNull(bpm)
        assertEquals(120f, bpm!!, 1f)
        assertNull(TunerLogic.tapTempoBpm(listOf(0L, 500L)))
    }

    @Test
    fun midiRoundTrip() {
        for (midi in listOf(28, 40, 60, 69, 76)) {
            val hz = TunerLogic.midiToHz(midi.toFloat())
            assertTrue(abs(TunerLogic.hzToMidi(hz) - midi) < 0.01f)
        }
        assertEquals("C4", TunerLogic.noteName(60))
        assertEquals("E1", TunerLogic.noteName(28))
    }
}
