package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AchievementsTest {

    private val dayMs = 86_400_000L
    private val today = 200 * dayMs

    private fun recentDays(count: Int): List<Long> =
        (0 until count).map { today - it * dayMs }

    private fun song(id: String, artist: String, source: MusicPlatform) = Song(
        id = id,
        title = "歌$id",
        artist = artist,
        source = source,
    )

    @Test
    fun emptySnapshot_nothingUnlocked() {
        val badges = AchievementsLogic.evaluate(ListeningStatsSnapshot(), recentDays(30))
        assertTrue(badges.isNotEmpty())
        assertTrue(badges.none { it.unlocked })
        assertTrue(badges.all { it.progress == 0f })
    }

    @Test
    fun derivedFromRealStats() {
        val snapshot = ListeningStatsSnapshot(
            songs = listOf(
                SongPlayStat(
                    song = song("1", "甲", MusicPlatform.NETEASE),
                    playCount = 60,
                    listenedMs = 60L * 240_000L,
                    lastPlayedAt = today,
                ),
                SongPlayStat(
                    song = song("2", "乙/丙", MusicPlatform.QQ),
                    playCount = 40,
                    listenedMs = 40L * 240_000L,
                    lastPlayedAt = today,
                ),
            ),
            days = (0 until 7).map { daysAgo ->
                DayPlayStat(
                    dayStartMs = today - daysAgo * dayMs,
                    listenedMs = 3_600_000L,
                    playCount = 15,
                    nightListenedMs = 1_800_000L,
                    morningListenedMs = 600_000L,
                )
            },
        )
        val badges = AchievementsLogic.evaluate(snapshot, recentDays(30))
            .associateBy { it.id }

        // 100 首、单曲 50 次、连续 7 天、深夜 3.5 小时、清晨 70 分钟
        assertTrue(badges.getValue("first_song").unlocked)
        assertTrue(badges.getValue("plays_100").unlocked)
        assertFalse(badges.getValue("plays_500").unlocked)
        assertEquals(100L, badges.getValue("plays_500").current)
        assertTrue(badges.getValue("top_song_50").unlocked)
        assertTrue(badges.getValue("streak_7").unlocked)
        assertFalse(badges.getValue("streak_30").unlocked)
        assertTrue(badges.getValue("night_1h").unlocked)
        assertFalse(badges.getValue("night_10h").unlocked)
        assertTrue(badges.getValue("morning_1h").unlocked)
        // 歌手：甲、乙、丙共 3 位；平台 2 个
        assertEquals(3L, badges.getValue("artists_50").current)
        assertEquals(2L, badges.getValue("platforms_4").current)
        // 进度封顶不超 1
        assertTrue(badges.values.all { it.progress in 0f..1f })
    }

    @Test
    fun streak_countsFromYesterdayWhenTodayEmpty() {
        val snapshot = ListeningStatsSnapshot(
            days = (1 until 4).map { daysAgo ->
                DayPlayStat(
                    dayStartMs = today - daysAgo * dayMs,
                    listenedMs = 600_000L,
                    playCount = 3,
                )
            },
        )
        assertEquals(3, AchievementsLogic.streakDays(snapshot, recentDays(30)))
    }

    @Test
    fun streak_breaksOnGapAndIgnoresPassingPlays() {
        val snapshot = ListeningStatsSnapshot(
            days = listOf(
                DayPlayStat(today, listenedMs = 600_000L, playCount = 3),
                // 昨天只听了 30 秒（路过点开）：不算听歌日，连续断在这里
                DayPlayStat(today - dayMs, listenedMs = 30_000L, playCount = 1),
                DayPlayStat(today - 2 * dayMs, listenedMs = 600_000L, playCount = 3),
            ),
        )
        assertEquals(1, AchievementsLogic.streakDays(snapshot, recentDays(30)))
    }

    @Test
    fun nightAndMorningHours_classified() {
        assertTrue(ListeningStatsLogic.isNightHour(23))
        assertTrue(ListeningStatsLogic.isNightHour(0))
        assertTrue(ListeningStatsLogic.isNightHour(4))
        assertFalse(ListeningStatsLogic.isNightHour(5))
        assertFalse(ListeningStatsLogic.isNightHour(22))
        assertTrue(ListeningStatsLogic.isMorningHour(5))
        assertTrue(ListeningStatsLogic.isMorningHour(7))
        assertFalse(ListeningStatsLogic.isMorningHour(8))
        assertFalse(ListeningStatsLogic.isNightHour(-1))
    }

    @Test
    fun applyListening_recordsNightAndMorning() {
        val base = ListeningStatsSnapshot()
        val night = ListeningStatsLogic.applyListening(
            snapshot = base,
            song = song("1", "甲", MusicPlatform.NETEASE),
            listenedDeltaMs = 120_000L,
            effectivePlay = true,
            dayStartMs = today,
            nowMs = today + 23L * 3_600_000L,
            hourOfDay = 23,
        )
        assertEquals(120_000L, night.days.single().nightListenedMs)
        assertEquals(0L, night.days.single().morningListenedMs)

        val morning = ListeningStatsLogic.applyListening(
            snapshot = night,
            song = song("1", "甲", MusicPlatform.NETEASE),
            listenedDeltaMs = 60_000L,
            effectivePlay = false,
            dayStartMs = today,
            nowMs = today + 6L * 3_600_000L,
            hourOfDay = 6,
        )
        assertEquals(120_000L, morning.days.single().nightListenedMs)
        assertEquals(60_000L, morning.days.single().morningListenedMs)
        assertEquals(180_000L, morning.days.single().listenedMs)
    }
}
