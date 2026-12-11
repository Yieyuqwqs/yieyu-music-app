package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HearingCareTest {

    @Test
    fun cap_onlyAttenuates_neverBoosts() {
        // 上限 -6dB ≈ 0.501 倍
        assertEquals(
            0.501f,
            HearingCare.cappedTotalGain(2f, capEnabled = true, capDb = -6f),
            0.002f,
        )
        // 低于上限原样通过
        assertEquals(
            0.3f,
            HearingCare.cappedTotalGain(0.3f, capEnabled = true, capDb = -6f),
            0.001f,
        )
        // 关时原样
        assertEquals(
            3f,
            HearingCare.cappedTotalGain(3f, capEnabled = false, capDb = -24f),
            0.001f,
        )
        // 脏值回退安全
        assertEquals(
            1f,
            HearingCare.cappedTotalGain(Float.NaN, capEnabled = true, capDb = -6f),
            0.001f,
        )
    }

    @Test
    fun toneGain_hardSafetyCeiling() {
        // 无论传入多大，测试音增益不超过 -12dBFS
        val maxGain = HearingCare.dbToGain(HearingCare.TONE_MAX_DB)
        assertEquals(maxGain, HearingCare.toneGain(0f), 0.0001f)
        assertEquals(maxGain, HearingCare.toneGain(30f), 0.0001f)
        assertTrue(HearingCare.toneGain(-55f) < 0.01f)
    }

    @Test
    fun toneEnvelope_fadesAtEnds() {
        assertEquals(0f, HearingCare.toneEnvelope(0f), 0.001f)
        assertEquals(1f, HearingCare.toneEnvelope(0.5f), 0.001f)
        assertEquals(0f, HearingCare.toneEnvelope(1f), 0.001f)
    }

    @Test
    fun session_ascendingMethod_recordsThresholds() {
        val session = HearingCare.HearingTestSession(listOf(1000, 4000))
        assertEquals(1000, session.currentFrequencyHz)
        assertEquals(HearingCare.TONE_START_DB, session.currentLevelDb, 0.01f)
        // 没听到 → +5dB
        session.answer(heard = false)
        assertEquals(-50f, session.currentLevelDb, 0.01f)
        // 听到了 → 记阈值、下一频率、电平重置
        session.answer(heard = true)
        assertEquals(4000, session.currentFrequencyHz)
        assertEquals(HearingCare.TONE_START_DB, session.currentLevelDb, 0.01f)
        // 一路没听到到上限 → 标记 atLimit 并结束
        while (!session.isFinished) session.answer(heard = false)
        val thresholds = session.thresholds
        assertEquals(2, thresholds.size)
        assertEquals(-50f, thresholds[0].levelDb, 0.01f)
        assertFalse(thresholds[0].atLimit)
        assertEquals(HearingCare.TONE_MAX_DB, thresholds[1].levelDb, 0.01f)
        assertTrue(thresholds[1].atLimit)
        assertFalse(session.answer(heard = true))
    }

    private fun threshold(hz: Int, db: Float) =
        HearingCare.HearingTestSession.Threshold(hz, db, atLimit = false)

    @Test
    fun personalEq_flatHearing_flatCurve() {
        val gains = HearingCare.personalEqGainsDb(
            HearingCare.TEST_FREQUENCIES_HZ.map { threshold(it, -45f) },
        )
        assertEquals(31, gains.size)
        assertTrue(gains.all { it == 0f })
    }

    @Test
    fun personalEq_highFrequencyLoss_boostsHighs() {
        val gains = HearingCare.personalEqGainsDb(
            listOf(
                threshold(250, -50f), threshold(500, -50f),
                threshold(1000, -45f), threshold(2000, -40f),
                threshold(4000, -30f), threshold(8000, -20f),
            ),
        )
        assertEquals(31, gains.size)
        val band = { hz: Int -> gains[HearingCare.EQ_BAND_HZ.indexOf(hz)] }
        // 高频补偿明显高于低频，且单调递增趋势
        assertTrue(band(8000) > band(4000))
        assertTrue(band(4000) > band(1000))
        assertTrue(band(1000) > band(250))
        // 不超最大补偿、不出现极端衰减
        assertTrue(gains.all { it in -12f..12f })
        assertTrue(gains.max() <= HearingCare.PERSONAL_EQ_MAX_BOOST_DB)
    }

    @Test
    fun personalEq_tooFewThresholds_flat() {
        assertTrue(
            HearingCare.personalEqGainsDb(listOf(threshold(1000, -20f)))
                .all { it == 0f },
        )
        assertTrue(HearingCare.personalEqGainsDb(emptyList()).all { it == 0f })
    }
}
