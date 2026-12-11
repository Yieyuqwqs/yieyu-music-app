package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicAlarmMathTest {

    @Test
    fun oneShot_todayIfFutureElseTomorrow() {
        // 现在 06:30，闹钟 07:00 -> 今天
        assertEquals(
            0,
            MusicAlarmMath.nextTriggerDaysAhead(6 * 60 + 30, 3, 7, 0, 0),
        )
        // 现在 07:30，闹钟 07:00 -> 明天
        assertEquals(
            1,
            MusicAlarmMath.nextTriggerDaysAhead(7 * 60 + 30, 3, 7, 0, 0),
        )
    }

    @Test
    fun repeat_weekdayMaskSkipsWeekend() {
        val weekdays = 0b0011111 // bit0=周一 … bit4=周五
        // 周五 08:00 设工作日 07:00 -> 下周一（3 天后）
        assertEquals(
            3,
            MusicAlarmMath.nextTriggerDaysAhead(8 * 60, 5, 7, 0, weekdays),
        )
        // 周五 06:00 设工作日 07:00 -> 今天
        assertEquals(
            0,
            MusicAlarmMath.nextTriggerDaysAhead(6 * 60, 5, 7, 0, weekdays),
        )
        // 周日设周日闹钟且已过 -> 7 天后
        val sunday = 1 shl 6
        assertEquals(
            7,
            MusicAlarmMath.nextTriggerDaysAhead(8 * 60, 7, 7, 0, sunday),
        )
    }

    @Test
    fun exact_sameMinuteAlreadyPassedGoesTomorrow() {
        assertEquals(
            1,
            MusicAlarmMath.nextTriggerDaysAheadExact(7 * 60, 30, 3, 7, 0, 0),
        )
    }

    @Test
    fun fadeFactor_smoothstepBounds() {
        assertEquals(0f, MusicAlarmMath.fadeFactor(0L, 60_000L))
        assertEquals(1f, MusicAlarmMath.fadeFactor(60_000L, 60_000L))
        assertEquals(1f, MusicAlarmMath.fadeFactor(90_000L, 60_000L))
        assertEquals(1f, MusicAlarmMath.fadeFactor(0L, 0L))
        val quarter = MusicAlarmMath.fadeFactor(15_000L, 60_000L)
        val half = MusicAlarmMath.fadeFactor(30_000L, 60_000L)
        // smoothstep：四分之一时小于线性 0.25，一半时正好 0.5
        assertTrue(quarter < 0.25f)
        assertEquals(0.5f, half, 0.001f)
    }

    @Test
    fun repeatLabel_humanReadable() {
        assertEquals("仅一次", MusicAlarmMath.repeatLabel(0))
        assertEquals("每天", MusicAlarmMath.repeatLabel(0b1111111))
        assertEquals("工作日", MusicAlarmMath.repeatLabel(0b0011111))
        assertEquals("周末", MusicAlarmMath.repeatLabel(0b1100000))
        assertEquals("周一、周三", MusicAlarmMath.repeatLabel(0b0000101))
    }
}
