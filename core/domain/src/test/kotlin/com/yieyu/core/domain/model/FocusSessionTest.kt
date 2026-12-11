package com.yieyu.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusSessionTest {

    private val dayMs = 86_400_000L
    private val today = 100 * dayMs

    private fun record(
        daysAgo: Long,
        focusedMinutes: Long,
        completed: Boolean = true,
    ) = FocusRecord(
        dayStartMs = today - daysAgo * dayMs,
        plannedMinutes = 25,
        focusedMs = focusedMinutes * 60_000L,
        completed = completed,
        endedAtMs = today - daysAgo * dayMs + focusedMinutes * 60_000L,
    )

    private fun recentDays(count: Int): List<Long> =
        (0 until count).map { today - it * dayMs }

    @Test
    fun durations_are25And45() {
        assertEquals(listOf(25, 45), FocusLogic.DURATIONS_MINUTES)
    }

    @Test
    fun remainingAndProgress_clamp() {
        assertEquals(0L, FocusLogic.remainingMs(endAtMs = 1_000L, nowMs = 2_000L))
        assertEquals(500L, FocusLogic.remainingMs(endAtMs = 1_500L, nowMs = 1_000L))
        assertEquals(0f, FocusLogic.progress(elapsedMs = 10L, plannedMs = 0L))
        assertEquals(1f, FocusLogic.progress(elapsedMs = 2_000L, plannedMs = 1_000L))
        val half = FocusLogic.progress(elapsedMs = 500L, plannedMs = 1_000L)
        assertTrue(half > 0.49f && half < 0.51f)
    }

    @Test
    fun stats_aggregatesTodayWeekAndStreak() {
        val records = listOf(
            record(daysAgo = 0, focusedMinutes = 25),
            record(daysAgo = 1, focusedMinutes = 45),
            record(daysAgo = 2, focusedMinutes = 10, completed = false),
            record(daysAgo = 10, focusedMinutes = 25),
        )
        val stats = FocusLogic.stats(records, recentDays(30))
        assertEquals(4, stats.totalSessions)
        assertEquals(3, stats.completedSessions)
        assertEquals((25L + 45 + 10 + 25) * 60_000L, stats.totalFocusedMs)
        assertEquals(25L * 60_000L, stats.todayFocusedMs)
        assertEquals((25L + 45 + 10) * 60_000L, stats.weekFocusedMs)
        assertEquals(3, stats.streakDays)
    }

    @Test
    fun stats_streakCountsFromYesterdayWhenTodayNotYet() {
        val records = listOf(
            record(daysAgo = 1, focusedMinutes = 25),
            record(daysAgo = 2, focusedMinutes = 25),
        )
        assertEquals(2, FocusLogic.stats(records, recentDays(30)).streakDays)
    }

    @Test
    fun stats_shortSessionDoesNotCountAsFocusDay() {
        // 只专注 2 分钟就关：时长照记，但不算连续天数的一天
        val records = listOf(record(daysAgo = 0, focusedMinutes = 2, completed = false))
        val stats = FocusLogic.stats(records, recentDays(30))
        assertEquals(0, stats.streakDays)
        assertEquals(2L * 60_000L, stats.todayFocusedMs)
    }

    @Test
    fun codec_roundTripAndSkipsBadLines() {
        val records = listOf(record(0, 25), record(1, 45, completed = false))
        val decoded = FocusLogic.decode(FocusLogic.encode(records) + "\n坏行\n1,2,3")
        // encode/decode 经 sanitize 按 endedAtMs 升序（旧→新）落盘，
        // 超上限淘汰最旧靠这个顺序；往返后是时间序而非入参序。
        // 全字段相等断言，比逐字段更严。
        assertEquals(listOf(records[1], records[0]), decoded)
        assertTrue(FocusLogic.decode(null).isEmpty())
        assertTrue(FocusLogic.decode("").isEmpty())
    }

    @Test
    fun sanitize_dropsInvalidAndCaps() {
        val dirty = listOf(
            record(0, 25),
            FocusRecord(dayStartMs = 0L, plannedMinutes = 25, focusedMs = 1_000L,
                completed = true, endedAtMs = 1L),
            FocusRecord(dayStartMs = today, plannedMinutes = 99_999,
                focusedMs = Long.MAX_VALUE / 2, completed = true, endedAtMs = 2L),
        )
        val clean = FocusLogic.sanitize(dirty)
        assertEquals(2, clean.size)
        assertTrue(clean.all { it.focusedMs <= 24L * 60 * 60 * 1000 })
        assertTrue(clean.all { it.plannedMinutes <= 24 * 60 })
    }
}
