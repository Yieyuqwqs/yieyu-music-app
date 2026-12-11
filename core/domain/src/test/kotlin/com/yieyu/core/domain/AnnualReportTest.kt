package com.yieyu.core.domain

import com.yieyu.core.domain.model.AnnualReportLogic
import com.yieyu.core.domain.model.DayPlayStat
import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPlayStat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnualReportTest {

    // 用固定日界模拟一年：每天 86400000ms，365 天，12 个月均分仅为测试方便
    private val dayMs = 86_400_000L
    private val yearStart = 1_700_000_000_000L
    private val yearDayStarts = List(365) { yearStart + it * dayMs }
    private val yearEnd = yearStart + 365 * dayMs
    private val monthStarts = List(12) { yearStart + it * 30 * dayMs }

    private fun song(id: String, artist: String = "歌手$id") =
        Song(id = id, title = "歌$id", artist = artist)

    private fun build(snapshot: ListeningStatsSnapshot) = AnnualReportLogic.build(
        snapshot = snapshot,
        year = 2026,
        yearStartMs = yearStart,
        yearEndMs = yearEnd,
        monthStartsMs = monthStarts,
        yearDayStartsMs = yearDayStarts,
    )

    @Test
    fun emptySnapshot_isHonestEmpty() {
        val report = build(ListeningStatsSnapshot())
        assertFalse(report.hasData)
        assertEquals(0L, report.listenedMs)
        assertEquals(0, report.activeDays)
        assertEquals(-1, report.busiestMonthIndex)
        assertNull(report.busiestDay)
        assertTrue(report.topSongs.isEmpty())
        assertEquals(List(12) { 0L }, report.monthlyListenedMs)
    }

    @Test
    fun totals_comeFromDaysInYearOnly() {
        val inYear = listOf(
            DayPlayStat(yearDayStarts[0], listenedMs = 60_000L, playCount = 2),
            DayPlayStat(yearDayStarts[40], listenedMs = 120_000L, playCount = 3),
        )
        val outOfYear = listOf(
            DayPlayStat(yearStart - dayMs, listenedMs = 999_000L, playCount = 99),
            DayPlayStat(yearEnd, listenedMs = 999_000L, playCount = 99),
        )
        val report = build(ListeningStatsSnapshot(days = inYear + outOfYear))
        assertTrue(report.hasData)
        assertEquals(inYear.sumOf { it.listenedMs }, report.listenedMs)
        assertEquals(inYear.sumOf { it.playCount }, report.playCount)
        assertEquals(inYear.size, report.activeDays)
        assertEquals(yearDayStarts[0], report.firstActiveDayStartMs)
        assertEquals(yearDayStarts[40], report.busiestDay?.dayStartMs)
    }

    @Test
    fun monthlyDistribution_andBusiestMonth() {
        // monthStarts 每 30 天一个月：第 0 天在 1 月，第 65 天在 3 月（下标 2）
        val days = listOf(
            DayPlayStat(yearDayStarts[0], listenedMs = 10_000L, playCount = 1),
            DayPlayStat(yearDayStarts[65], listenedMs = 50_000L, playCount = 1),
            DayPlayStat(yearDayStarts[66], listenedMs = 50_000L, playCount = 1),
        )
        val report = build(ListeningStatsSnapshot(days = days))
        assertEquals(10_000L, report.monthlyListenedMs[0])
        assertEquals(50_000L + 50_000L, report.monthlyListenedMs[2])
        assertEquals(2, report.busiestMonthIndex)
        assertEquals(days.sumOf { it.listenedMs }, report.monthlyListenedMs.sum())
    }

    @Test
    fun longestStreak_countsConsecutiveDays() {
        val streakStart = 100
        val streakLength = 5
        val days = (0 until streakLength).map {
            DayPlayStat(yearDayStarts[streakStart + it], listenedMs = 1_000L, playCount = 1)
        } + DayPlayStat(yearDayStarts[200], listenedMs = 1_000L, playCount = 1)
        val report = build(ListeningStatsSnapshot(days = days))
        assertEquals(streakLength, report.longestStreakDays)
        assertEquals(days.size, report.activeDays)
    }

    @Test
    fun topSongs_onlyHeardInYear_rankedByCumulativeCount() {
        val heardInYear = SongPlayStat(
            song = song("1"), playCount = 7, listenedMs = 700L,
            lastPlayedAt = yearStart + dayMs,
        )
        val heardLastYear = SongPlayStat(
            song = song("2"), playCount = 99, listenedMs = 9900L,
            lastPlayedAt = yearStart - dayMs,
        )
        val report = build(
            ListeningStatsSnapshot(
                songs = listOf(heardInYear, heardLastYear),
                days = listOf(
                    DayPlayStat(yearDayStarts[0], listenedMs = 1_000L, playCount = 1),
                ),
            ),
        )
        // 去年听的歌哪怕累计次数再高，也不进今年榜单
        assertEquals(listOf("1"), report.topSongs.map { it.song.id })
        assertEquals(1, report.distinctSongsHeard)
        assertTrue(report.songRankingIsCumulative)
    }

    @Test
    fun availableYears_fromDayRecordsDescending() {
        val snapshot = ListeningStatsSnapshot(
            days = listOf(
                DayPlayStat(1_000L, listenedMs = 1L, playCount = 1),
                DayPlayStat(2_000L, listenedMs = 1L, playCount = 1),
                DayPlayStat(3_000L, listenedMs = 0L, playCount = 0),
            ),
        )
        val years = AnnualReportLogic.availableYears(snapshot) { dayStart ->
            if (dayStart < 2_000L) 2025 else 2026
        }
        assertEquals(listOf(2026, 2025), years)
    }
}
