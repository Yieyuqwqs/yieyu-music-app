package com.yieyu.feature.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EqEditorMathTest {

    @Test
    fun indexFloatAt_mapsCentersAndClamps() {
        // 绘图区 x=38..348，31 段，每段 10px，第一段中心 43，最后一段中心 343
        assertEquals(0f, eqIndexFloatAt(43f, 38f, 310f, 31), 0.001f)
        assertEquals(30f, eqIndexFloatAt(343f, 38f, 310f, 31), 0.001f)
        assertEquals(0f, eqIndexFloatAt(-100f, 38f, 310f, 31), 0.001f)
        assertEquals(30f, eqIndexFloatAt(9999f, 38f, 310f, 31), 0.001f)
    }

    @Test
    fun dbAt_topIsPlus12_bottomIsMinus12_centerSnapsZero() {
        assertEquals(12f, eqDbAt(0f, 0f, 400f), 0.001f)
        assertEquals(-12f, eqDbAt(400f, 0f, 400f), 0.001f)
        assertEquals(0f, eqDbAt(200f, 0f, 400f), 0.001f)
        // 中线附近 ±0.35dB 内吸附 0
        assertEquals(0f, eqDbAt(195f, 0f, 400f), 0.001f)
        assertTrue(eqDbAt(180f, 0f, 400f) > 0.35f)
    }

    @Test
    fun stroke_sweepInterpolatesEveryCrossedBand() {
        val gains = FloatArray(31)
        val band = eqApplyStroke(gains, fromIndex = 2f, fromDb = 0f, toIndex = 8f, toDb = 12f)
        assertEquals(8, band)
        assertEquals(0f, gains[2], 0.001f)
        assertEquals(6f, gains[5], 0.001f)
        assertEquals(12f, gains[8], 0.001f)
        // 没扫到的段不动
        assertEquals(0f, gains[9], 0.001f)
        assertEquals(0f, gains[1], 0.001f)
    }

    @Test
    fun stroke_reverseSweepAndSingleBand() {
        val gains = FloatArray(31) { 3f }
        eqApplyStroke(gains, fromIndex = 10f, fromDb = -6f, toIndex = 4f, toDb = 6f)
        assertEquals(6f, gains[4], 0.001f)
        assertEquals(0f, gains[7], 0.001f)
        assertEquals(-6f, gains[10], 0.001f)

        val single = FloatArray(31)
        val band = eqApplyStroke(single, fromIndex = 15.2f, fromDb = 4f, toIndex = 15.2f, toDb = -8f)
        assertEquals(15, band)
        assertEquals(-8f, single[15], 0.001f)
        assertEquals(0f, single[14], 0.001f)
        assertEquals(0f, single[16], 0.001f)
    }

    @Test
    fun reducer_eqGainsChanged_clampsAndRejectsWrongSize() {
        val initial = PlayerUiState(eqPreset = EqPreset.BASS, eqCustomName = "我的")
        val next = PlayerReducer.reduce(
            initial,
            PlayerIntent.EqGainsChanged(FloatArray(31) { if (it == 0) 99f else -99f }, commit = true),
        )
        assertEquals(12f, next.eqGains[0], 0.001f)
        assertEquals(-12f, next.eqGains[1], 0.001f)
        assertTrue(next.eqEnabled)
        assertEquals(EqPreset.OFF, next.eqPreset)
        assertEquals(null, next.eqCustomName)

        val rejected = PlayerReducer.reduce(
            initial,
            PlayerIntent.EqGainsChanged(FloatArray(10), commit = true),
        )
        assertEquals(initial.eqGains.toList(), rejected.eqGains.toList())
    }
}
