package com.yieyu.core.domain.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelBalanceTest {

    @Test
    fun center_isIdentity() {
        assertArrayEquals(
            intArrayOf(12345, -23456),
            ChannelBalanceLogic.processFrame(12345, -23456, 0f, MonoMode.OFF),
        )
        assertTrue(ChannelBalanceLogic.isNeutral(0f, MonoMode.OFF))
        assertFalse(ChannelBalanceLogic.isNeutral(0.1f, MonoMode.OFF))
        assertFalse(ChannelBalanceLogic.isNeutral(0f, MonoMode.LEFT))
    }

    @Test
    fun fullRight_silencesLeftOnly() {
        assertArrayEquals(
            intArrayOf(0, 8000),
            ChannelBalanceLogic.processFrame(8000, 8000, 1f, MonoMode.OFF),
        )
        assertArrayEquals(
            intArrayOf(8000, 0),
            ChannelBalanceLogic.processFrame(8000, 8000, -1f, MonoMode.OFF),
        )
    }

    @Test
    fun halfRight_attenuatesLeftHalf() {
        val frame = ChannelBalanceLogic.processFrame(10000, 10000, 0.5f, MonoMode.OFF)
        assertEquals(5000, frame[0])
        assertEquals(10000, frame[1])
    }

    @Test
    fun monoLeft_mixesBothChannelsToLeftEar() {
        // 只取左声道会丢右声道内容；下混后两边都在
        assertArrayEquals(
            intArrayOf(2000, 0),
            ChannelBalanceLogic.processFrame(1000, 3000, 0f, MonoMode.LEFT),
        )
        assertArrayEquals(
            intArrayOf(0, 2000),
            ChannelBalanceLogic.processFrame(1000, 3000, 0f, MonoMode.RIGHT),
        )
        assertArrayEquals(
            intArrayOf(2000, 2000),
            ChannelBalanceLogic.processFrame(1000, 3000, 0f, MonoMode.BOTH),
        )
    }

    @Test
    fun balanceThenMono_composesPredictably() {
        // 平衡推满左（右声道静音）+ 单耳右耳：右耳听到左声道内容下混
        assertArrayEquals(
            intArrayOf(0, 4000),
            ChannelBalanceLogic.processFrame(8000, 8000, -1f, MonoMode.RIGHT),
        )
    }

    @Test
    fun nanAndOutOfRange_clamped() {
        assertEquals(0f, ChannelBalanceLogic.clampBalance(Float.NaN), 0f)
        assertEquals(1f, ChannelBalanceLogic.clampBalance(5f), 0f)
        assertEquals(-1f, ChannelBalanceLogic.clampBalance(-5f), 0f)
        assertArrayEquals(
            intArrayOf(1000, 1000),
            ChannelBalanceLogic.processFrame(1000, 1000, Float.NaN, MonoMode.OFF),
        )
    }

    @Test
    fun extremes_noOverflow() {
        val frame = ChannelBalanceLogic.processFrame(
            Short.MAX_VALUE, Short.MAX_VALUE, 0f, MonoMode.BOTH,
        )
        assertEquals(Short.MAX_VALUE.toInt(), frame[0])
        val negative = ChannelBalanceLogic.processFrame(
            Short.MIN_VALUE, Short.MIN_VALUE, 0f, MonoMode.LEFT,
        )
        assertEquals(Short.MIN_VALUE.toInt(), negative[0])
    }

    @Test
    fun monoMode_fromOrdinalFallsBack() {
        assertEquals(MonoMode.OFF, MonoMode.fromOrdinal(99))
        assertEquals(MonoMode.RIGHT, MonoMode.fromOrdinal(2))
    }
}
