package com.yieyu.core.domain

import com.yieyu.core.domain.model.DayPlayStat
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.ListeningStatsLogic
import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.PlayRecord
import com.yieyu.core.domain.model.SmartPlaylists
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPlayStat
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.util.StatsSessionTracker
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListeningStatsTest {

    private fun song(id: String, artist: String = "歌手$id", source: MusicPlatform = MusicPlatform.NETEASE) =
        Song(id = id, title = "歌$id", artist = artist, durationMs = 240_000L, source = source)

    // ---------- 有效播放判定 ----------

    @Test
    fun effectivePlay_thirtySecondsCounts() {
        assertTrue(ListeningStatsLogic.isEffectivePlay(30_000L, 240_000L))
        assertFalse(ListeningStatsLogic.isEffectivePlay(29_999L, 240_000L))
    }

    @Test
    fun effectivePlay_halfOfShortSongCountsWithFloor() {
        // 40 秒的歌听 20 秒 = 一半，且超过 10 秒下限
        assertTrue(ListeningStatsLogic.isEffectivePlay(20_000L, 40_000L))
        // 16 秒的铃声听 8 秒 = 一半，但低于下限，不算
        assertFalse(ListeningStatsLogic.isEffectivePlay(8_000L, 16_000L))
        // 时长未知只认 30 秒
        assertFalse(ListeningStatsLogic.isEffectivePlay(20_000L, 0L))
    }

    // ---------- 结算合并 ----------

    @Test
    fun applyListening_accumulatesSongAndDay() {
        var snapshot = ListeningStatsSnapshot()
        snapshot = ListeningStatsLogic.applyListening(
            snapshot, song("1"), 40_000L, effectivePlay = true, dayStartMs = 1_000L, nowMs = 5_000L,
        )
        snapshot = ListeningStatsLogic.applyListening(
            snapshot, song("1"), 10_000L, effectivePlay = false, dayStartMs = 1_000L, nowMs = 6_000L,
        )
        // 同 id 不同平台是两首歌
        snapshot = ListeningStatsLogic.applyListening(
            snapshot, song("1", source = MusicPlatform.QQ), 35_000L,
            effectivePlay = true, dayStartMs = 2_000L, nowMs = 7_000L,
        )
        assertEquals(2, snapshot.songs.size)
        val netease = snapshot.songs.first { it.song.source == MusicPlatform.NETEASE }
        assertEquals(1, netease.playCount)
        assertEquals(50_000L, netease.listenedMs)
        assertEquals(2, snapshot.days.size)
        assertEquals(50_000L, snapshot.days.first { it.dayStartMs == 1_000L }.listenedMs)
        assertEquals(85_000L, snapshot.totalListenedMs)
        assertEquals(2, snapshot.totalPlayCount)
    }

    @Test
    fun topArtists_splitsCollaborations() {
        val snapshot = ListeningStatsSnapshot(
            songs = listOf(
                SongPlayStat(song("1", artist = "甲/乙"), playCount = 3, listenedMs = 90_000L),
                SongPlayStat(song("2", artist = "甲"), playCount = 2, listenedMs = 60_000L),
                SongPlayStat(song("3", artist = "丙"), playCount = 0, listenedMs = 10_000L),
            ),
        )
        val artists = ListeningStatsLogic.topArtists(snapshot)
        assertEquals(listOf("甲", "乙"), artists.map { it.artist })
        assertEquals(5, artists[0].playCount)
        assertEquals(2, artists[0].songCount)
    }

    @Test
    fun weekSeries_fillsMissingDaysWithZero() {
        val snapshot = ListeningStatsSnapshot(
            days = listOf(DayPlayStat(dayStartMs = 200L, listenedMs = 60_000L, playCount = 1)),
        )
        val week = ListeningStatsLogic.weekSeries(snapshot, listOf(100L, 200L, 300L))
        assertEquals(listOf(0L, 60_000L, 0L), week.map { it.listenedMs })
    }

    // ---------- 会话折算 ----------

    @Test
    fun tracker_countsEffectiveOnceAndFlushesOnPause() {
        val tracker = StatsSessionTracker()
        val track = song("1")
        var flushes = tracker.onSample(0L, track, true, false, 0L, 240_000L, 1f)
        assertTrue(flushes.isEmpty())
        // 听 31 秒（1 秒一采样）
        var effectiveCount = 0
        for (second in 1..31) {
            flushes = tracker.onSample(
                second * 1000L, track, true, false, second * 1000L, 240_000L, 1f,
            )
            effectiveCount += flushes.count { it.effectivePlay }
        }
        // 跨过 30 秒门槛时应已产出一次有效播放结算，且只记一次
        assertEquals(1, effectiveCount)
        // 暂停结算尾巴，但不重复计数
        val pauseFlushes = tracker.onSample(32_000L, track, false, false, 32_000L, 240_000L, 1f)
        assertTrue(pauseFlushes.none { it.effectivePlay })
    }

    @Test
    fun tracker_replayCountsAgainAndSpeedScales() {
        val tracker = StatsSessionTracker()
        val track = song("1")
        tracker.onSample(0L, track, true, false, 0L, 240_000L, 2f)
        var effective = 0
        // 2 倍速听 16 秒墙钟 = 32 秒内容，跨门槛
        for (second in 1..16) {
            effective += tracker.onSample(
                second * 1000L, track, true, false, second * 2000L, 240_000L, 2f,
            ).count { it.effectivePlay }
        }
        assertEquals(1, effective)
        // 进度回跳到开头（单曲循环重播），再听满应再记一次
        tracker.onSample(17_000L, track, true, false, 0L, 240_000L, 2f)
        for (second in 18..34) {
            effective += tracker.onSample(
                second * 1000L, track, true, false, (second - 17) * 2000L, 240_000L, 2f,
            ).count { it.effectivePlay }
        }
        assertEquals(2, effective)
    }

    @Test
    fun tracker_songChangeFlushesPrevious() {
        val tracker = StatsSessionTracker()
        tracker.onSample(0L, song("1"), true, false, 0L, 240_000L, 1f)
        tracker.onSample(10_000L, song("1"), true, false, 10_000L, 240_000L, 1f)
        val flushes = tracker.onSample(11_000L, song("2"), true, false, 0L, 240_000L, 1f)
        assertEquals(1, flushes.size)
        assertEquals("1", flushes[0].song.id)
        // 单 tick 增量有上限（防进程冻结把一夜算成听歌）：10 秒墙钟只记 5 秒
        assertEquals(5_000L, flushes[0].listenedDeltaMs)
        assertFalse(flushes[0].effectivePlay)
    }

    // ---------- 智能歌单 ----------

    @Test
    fun smart_recentlyMostPlayedFallsBackToRecentsWithoutStats() {
        val library = LibrarySnapshot(
            recents = listOf(PlayRecord(song("2"), 2_000L), PlayRecord(song("1"), 1_000L)),
        )
        val result = SmartPlaylists.recentlyMostPlayed(
            ListeningStatsSnapshot(), library, nowMs = 3_000L,
        )
        assertEquals(listOf("2", "1"), result.map { it.id })
    }

    @Test
    fun smart_recentlyMostPlayedRanksByCountWithinWindow() {
        val now = 100L * 24 * 60 * 60 * 1000
        val stats = ListeningStatsSnapshot(
            songs = listOf(
                SongPlayStat(song("old"), playCount = 99, listenedMs = 1L, lastPlayedAt = 1L),
                SongPlayStat(song("a"), playCount = 3, listenedMs = 1L, lastPlayedAt = now),
                SongPlayStat(song("b"), playCount = 5, listenedMs = 1L, lastPlayedAt = now),
            ),
        )
        val result = SmartPlaylists.recentlyMostPlayed(stats, LibrarySnapshot(), nowMs = now)
        // 窗口外的高频老歌不进「最近常听」
        assertEquals(listOf("b", "a"), result.map { it.id })
    }

    @Test
    fun smart_poolDedupesAndPlatformFilter() {
        val library = LibrarySnapshot(
            favorites = listOf(song("1"), song("2", source = MusicPlatform.QQ)),
            playlists = listOf(
                UserPlaylist(
                    id = "p1", name = "单", createdAt = 0L,
                    songs = listOf(song("1"), song("3", source = MusicPlatform.KUWO)),
                ),
            ),
            recents = listOf(PlayRecord(song("4"), 1L)),
        )
        assertEquals(4, SmartPlaylists.pool(library).size)
        assertEquals(
            listOf("2"),
            SmartPlaylists.byPlatform(library, MusicPlatform.QQ).map { it.id },
        )
        // 最近播放不进平台筛选
        assertEquals(
            listOf("1"),
            SmartPlaylists.byPlatform(library, MusicPlatform.NETEASE).map { it.id },
        )
        val counts = SmartPlaylists.platformCounts(library)
        assertEquals(1, counts[MusicPlatform.KUWO])
        assertEquals(null, counts[MusicPlatform.BILIBILI])
    }

    @Test
    fun smart_randomRoamRespectsLimitAndPool() {
        val library = LibrarySnapshot(favorites = (1..10).map { song(it.toString()) })
        val roam = SmartPlaylists.randomRoam(library, limit = 3, random = Random(42))
        assertEquals(3, roam.size)
        assertEquals(3, roam.distinctBy { it.id }.size)
    }
}
