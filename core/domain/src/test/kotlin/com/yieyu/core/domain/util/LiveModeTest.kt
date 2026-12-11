package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveModeTest {

    @Test
    fun recipe_withinPlayerContractRanges() {
        for (venue in LiveMode.Venue.entries) {
            for (intensity in listOf(0f, 0.5f, 1f, Float.NaN, -1f, 2f)) {
                val r = LiveMode.recipe(venue, intensity)
                assertTrue(r.reverbPreset in 1..13)
                assertTrue(r.reverbWet in 0f..1f)
                assertTrue(r.reverbDry in 0f..2f)
                assertTrue(r.reverbWetGain in 0f..2.4f)
                assertTrue(r.surroundMode in 0..3)
                assertTrue(r.surroundAmount in 0f..1f)
                // 推子值与湿增益自洽（wet = wetGain/2.4）
                assertEquals(r.reverbWetGain / 2.4f, r.reverbWet, 0.001f)
            }
        }
    }

    @Test
    fun recipe_intensityMonotonic() {
        val low = LiveMode.recipe(LiveMode.Venue.ARENA, 0f)
        val mid = LiveMode.recipe(LiveMode.Venue.ARENA, 0.5f)
        val high = LiveMode.recipe(LiveMode.Venue.ARENA, 1f)
        assertTrue(low.reverbWetGain < mid.reverbWetGain)
        assertTrue(mid.reverbWetGain < high.reverbWetGain)
        assertTrue(low.surroundAmount < high.surroundAmount)
        // 强度越大干声越退（距离感）
        assertTrue(low.reverbDry > high.reverbDry)
        // 拉满 = 房间校准湿量，不超
        assertEquals(
            LiveMode.Venue.ARENA.roomWet,
            high.reverbWetGain,
            0.001f,
        )
    }

    @Test
    fun venues_useDistinctRooms() {
        val presets = LiveMode.Venue.entries.map { it.reverbPreset }
        assertEquals(presets.size, presets.toSet().size)
    }
}
