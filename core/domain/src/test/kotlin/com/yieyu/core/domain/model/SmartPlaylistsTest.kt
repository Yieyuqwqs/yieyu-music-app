package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 智能歌单纯逻辑：并集去重顺序、最近常听的排序/窗口回退、无统计时退回最近播放。
 * 这里错了用户看到的是重复歌、空列表或顺序莫名其妙，不会报错。
 */
class SmartPlaylistsTest {

    private fun song(id: String, source: MusicPlatform = MusicPlatform.NETEASE) =
        Song(id = id, title = "歌$id", artist = "歌手", source = source)

    private fun playlist(id: String, songs: List<Song>) =
        UserPlaylist(id = id, name = "单$id", createdAt = 0L, songs = songs)

    @Test
    fun pool_dedupesByPlatformAndIdKeepingFavoriteOrder() {
        val snapshot = LibrarySnapshot(
            favorites = listOf(song("1"), song("2")),
            playlists = listOf(playlist("p", listOf(song("2"), song("3"), song("1", MusicPlatform.QQ)))),
            recents = listOf(PlayRecord(song("3"), 9L), PlayRecord(song("4"), 8L)),
        )
        // 同 id 不同平台是两首；收藏顺序优先，歌单/最近只补新歌
        assertEquals(
            listOf("1" to MusicPlatform.NETEASE, "2" to MusicPlatform.NETEASE,
                "3" to MusicPlatform.NETEASE, "1" to MusicPlatform.QQ, "4" to MusicPlatform.NETEASE),
            SmartPlaylists.pool(snapshot).map { it.id to it.source },
        )
    }

    @Test
    fun pool_skipsBlankIds() {
        val snapshot = LibrarySnapshot(favorites = listOf(song(""), song("  "), song("1")))
        assertEquals(listOf("1"), SmartPlaylists.pool(snapshot).map { it.id })
    }

    @Test
    fun recentlyMostPlayed_noStatsFallsBackToRecentsDeduped() {
        val snapshot = LibrarySnapshot(
            recents = listOf(
                PlayRecord(song("1"), 30L),
                PlayRecord(song("2"), 20L),
                PlayRecord(song("1"), 10L),
            ),
        )
        val result = SmartPlaylists.recentlyMostPlayed(
            ListeningStatsSnapshot(), snapshot, nowMs = 100L,
        )
        assertEquals(listOf("1", "2"), result.map { it.id })
    }

    @Test
    fun recentlyMostPlayed_sortsByCountThenListenedThenRecent() {
        val now = 10_000_000L
        val stats = ListeningStatsSnapshot(
            songs = listOf(
                SongPlayStat(song("a"), playCount = 5, listenedMs = 100L, lastPlayedAt = now),
                SongPlayStat(song("b"), playCount = 9, listenedMs = 1L, lastPlayedAt = now - 5_000L),
                SongPlayStat(song("c"), playCount = 5, listenedMs = 200L, lastPlayedAt = now - 9_000L),
                SongPlayStat(song("d"), playCount = 5, listenedMs = 100L, lastPlayedAt = now - 1_000L),
                // 没跨过有效门槛的（次数 0）不进榜，哪怕听了很久
                SongPlayStat(song("e"), playCount = 0, listenedMs = 999_999L, lastPlayedAt = now),
            ),
        )
        val result = SmartPlaylists.recentlyMostPlayed(stats, LibrarySnapshot(), nowMs = now)
        assertEquals(listOf("b", "c", "a", "d"), result.map { it.id })
    }

    @Test
    fun recentlyMostPlayed_windowFiltersAndEmptyWindowWidens() {
        val day = 24L * 60 * 60 * 1000
        val now = 100 * day
        val stats = ListeningStatsSnapshot(
            songs = listOf(
                SongPlayStat(song("old"), playCount = 99, lastPlayedAt = now - 60 * day),
                SongPlayStat(song("new"), playCount = 1, lastPlayedAt = now - day),
            ),
        )
        // 窗口内有歌：只看窗口内，老歌王不霸榜
        assertEquals(
            listOf("new"),
            SmartPlaylists.recentlyMostPlayed(stats, LibrarySnapshot(), nowMs = now).map { it.id },
        )
        // 窗口内为空（隔了一个月回来）：放宽到全部，不给空列表
        val later = SmartPlaylists.recentlyMostPlayed(
            stats, LibrarySnapshot(), nowMs = now + 90 * day,
        )
        assertEquals(listOf("old", "new"), later.map { it.id })
    }

    @Test
    fun recentlyMostPlayed_limitClampedAtZero() {
        val snapshot = LibrarySnapshot(recents = listOf(PlayRecord(song("1"), 1L)))
        assertTrue(
            SmartPlaylists.recentlyMostPlayed(
                ListeningStatsSnapshot(), snapshot, nowMs = 0L, limit = -5,
            ).isEmpty(),
        )
        assertEquals(
            1,
            SmartPlaylists.recentlyMostPlayed(
                ListeningStatsSnapshot(), snapshot, nowMs = 0L, limit = 50,
            ).size,
        )
    }

    @Test
    fun randomRoam_drawsFromPoolWithoutDuplicates() {
        val snapshot = LibrarySnapshot(
            favorites = (1..10).map { song("$it") },
            recents = listOf(PlayRecord(song("1"), 1L)),
        )
        val drawn = SmartPlaylists.randomRoam(snapshot, limit = 4, random = Random(42))
        assertEquals(4, drawn.size)
        assertEquals(4, drawn.map { it.id }.toSet().size)
        // 同种子同结果（可复现）；limit 超过池子就全给，不重复凑数
        assertEquals(drawn, SmartPlaylists.randomRoam(snapshot, limit = 4, random = Random(42)))
        assertEquals(10, SmartPlaylists.randomRoam(snapshot, limit = 99, random = Random(1)).size)
        assertTrue(SmartPlaylists.randomRoam(snapshot, limit = 0, random = Random(1)).isEmpty())
    }

    @Test
    fun byPlatform_excludesRecentsAndDedupes() {
        val snapshot = LibrarySnapshot(
            favorites = listOf(song("1", MusicPlatform.QQ), song("2")),
            playlists = listOf(
                playlist("p", listOf(song("1", MusicPlatform.QQ), song("3", MusicPlatform.QQ))),
            ),
            recents = listOf(PlayRecord(song("9", MusicPlatform.QQ), 1L)),
        )
        assertEquals(
            listOf("1", "3"),
            SmartPlaylists.byPlatform(snapshot, MusicPlatform.QQ).map { it.id },
        )
    }

    @Test
    fun platformCounts_onlyPlatformsWithSongs() {
        val snapshot = LibrarySnapshot(
            favorites = listOf(song("1"), song("2"), song("3", MusicPlatform.KUWO)),
        )
        assertEquals(
            mapOf(MusicPlatform.NETEASE to 2, MusicPlatform.KUWO to 1),
            SmartPlaylists.platformCounts(snapshot),
        )
        assertTrue(SmartPlaylists.platformCounts(LibrarySnapshot()).isEmpty())
    }
}
