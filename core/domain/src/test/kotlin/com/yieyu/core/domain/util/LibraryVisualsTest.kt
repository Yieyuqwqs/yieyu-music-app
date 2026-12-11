package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.ArtistSummary
import com.yieyu.core.domain.model.DayPlayStat
import com.yieyu.core.domain.model.DiaryEntry
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.PlayRecord
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPlayStat
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryVisualsTest {

    private fun song(
        id: String,
        artist: String = "歌手$id",
        album: String? = null,
        albumId: String? = null,
        cover: String? = "https://example.com/$id.jpg",
        source: MusicPlatform = MusicPlatform.NETEASE,
    ) = Song(
        id = id,
        title = "歌$id",
        artist = artist,
        album = album,
        albumId = albumId,
        coverUrl = cover,
        source = source,
    )

    // ------------------------------------------------------------ 封面墙

    @Test
    fun coverWall_playlistsFirstThenFavorites_customCoverWins() {
        val playlist = UserPlaylist(
            id = "p1",
            name = "夜跑",
            createdAt = 1L,
            songs = listOf(song("1")),
            customCoverPath = "file:///data/cover.jpg",
        )
        val snapshot = LibrarySnapshot(
            favorites = listOf(song("2"), song("3")),
            playlists = listOf(playlist),
        )
        val tiles = CoverWall.tiles(snapshot)
        assertEquals(3, tiles.size)
        assertEquals(CoverWall.Kind.PLAYLIST, tiles[0].kind)
        assertEquals("p1", tiles[0].playlistId)
        assertEquals("file:///data/cover.jpg", tiles[0].coverUrl)
        assertEquals(CoverWall.Kind.FAVORITE, tiles[1].kind)
        assertEquals("2", tiles[1].song?.id)
        // 高宽比确定性：同一 key 两次派生一致
        assertEquals(
            CoverWall.aspectOf(tiles[1].key),
            CoverWall.aspectOf(tiles[1].key),
            0f,
        )
    }

    @Test
    fun coverWall_emptyLibraryIsEmpty() {
        assertTrue(CoverWall.tiles(LibrarySnapshot()).isEmpty())
    }

    // ---------------------------------------------------------- 时间线回放

    @Test
    fun timeline_mergesRecentsAndStatsByIdentity_latestWins() {
        val recents = listOf(
            PlayRecord(song("1"), playedAt = 100L),
            PlayRecord(song("2"), playedAt = 300L),
        )
        val stats = ListeningStatsSnapshot(
            songs = listOf(
                SongPlayStat(song("1"), playCount = 5, listenedMs = 900L, lastPlayedAt = 200L),
                SongPlayStat(song("3"), playCount = 1, listenedMs = 60L, lastPlayedAt = 50L),
            ),
        )
        val events = TimelineReplay.events(recents, stats)
        assertEquals(listOf("3", "1", "2"), events.map { it.song.id })
        // 同曲合并：时刻取更晚，次数/时长来自统计
        assertEquals(200L, events[1].atMs)
        assertEquals(5, events[1].playCount)
        // 只有最近播放的歌不编次数
        assertNull(events[2].playCount)
    }

    @Test
    fun timeline_fractionAndNearestAreConsistent() {
        val events = TimelineReplay.events(
            recents = listOf(
                PlayRecord(song("1"), 0L + 1_000L),
                PlayRecord(song("2"), 11_000L),
                PlayRecord(song("3"), 101_000L),
            ),
            stats = ListeningStatsSnapshot(),
        )
        assertEquals(0f, TimelineReplay.fractionOf(events, 0), 0.001f)
        assertEquals(1f, TimelineReplay.fractionOf(events, 2), 0.001f)
        // 按真实时刻分布：第二首离起点近，位置远小于等距的 0.5
        assertTrue(TimelineReplay.fractionOf(events, 1) < 0.2f)
        assertEquals(1, TimelineReplay.nearestIndex(events, 12_000L))
        assertEquals(2, TimelineReplay.nearestIndex(events, 999_999L))
        assertEquals(-1, TimelineReplay.nearestIndex(emptyList(), 0L))
        assertEquals(0, TimelineReplay.indexAtFraction(events, 0f))
        assertEquals(2, TimelineReplay.indexAtFraction(events, 1f))
    }

    // ---------------------------------------------------------- 歌手关系图

    @Test
    fun relations_collaborationAndSameAlbumEdges() {
        val songs = listOf(
            song("1", artist = "甲/乙", album = "专辑A", albumId = "a1"),
            song("2", artist = "甲/乙", album = "专辑A", albumId = "a1"),
            song("3", artist = "丙", album = "专辑A", albumId = "a1"),
            song("4", artist = "丁", album = "专辑B", albumId = "b1"),
        )
        val graph = ArtistRelationGraph.fromSongs(songs)
        val collab = graph.edges.first {
            it.kind == ArtistRelationGraph.EdgeKind.COLLABORATION
        }
        assertEquals(setOf("甲", "乙"), setOf(collab.a, collab.b))
        assertEquals(2, collab.weight)
        assertEquals("合作 2 首", collab.label)
        // 丙与甲/乙同专辑；丁无关系不进图
        assertTrue(graph.edges.any {
            it.kind == ArtistRelationGraph.EdgeKind.SAME_ALBUM &&
                setOf(it.a, it.b) == setOf("甲", "丙")
        })
        assertTrue(graph.nodes.none { it.name == "丁" })
    }

    @Test
    fun relations_layoutCenterIsMostFrequent_andDeterministic() {
        val songs = listOf(
            song("1", artist = "甲/乙"),
            song("2", artist = "甲/丙"),
            song("3", artist = "甲/丁"),
        )
        val graph = ArtistRelationGraph.fromSongs(songs)
        val layout = ArtistRelationGraph.layout(graph)
        assertEquals(0.5f to 0.5f, layout["甲"])
        assertEquals(layout, ArtistRelationGraph.layout(graph))
        assertTrue(layout.values.all { it.first in 0f..1f && it.second in 0f..1f })
    }

    @Test
    fun relations_fromSimilarKeepsCooperationCounts() {
        val graph = ArtistRelationGraph.fromSimilar(
            centerName = "周杰伦",
            centerId = "6452",
            platform = MusicPlatform.NETEASE,
            similar = listOf(
                ArtistSummary(id = "1", name = "蔡依林", relation = "合作 3 首"),
                ArtistSummary(id = null, name = "费玉清", relation = "合作 1 首"),
            ),
        )
        assertEquals("周杰伦", graph.nodes.first().name)
        assertEquals(3, graph.edges.first().weight)
        assertEquals("6452", graph.nodes.first().artistId)
        assertEquals(1, ArtistRelationGraph.cooperationCount("认不出的文案"))
    }

    // ------------------------------------------------------------ 心情日历

    @Test
    fun moodCalendar_mergesDiaryAndStats_intensityNormalizedInMonth() {
        val day1 = 1_000L
        val day2 = 2_000L
        val cells = MoodCalendar.cells(
            gridDayStarts = listOf(null, day1, day2, 3_000L),
            entries = listOf(DiaryEntry(dayStartMs = day1, moodNote = "今天不错")),
            statsDays = listOf(
                DayPlayStat(dayStartMs = day1, listenedMs = 100L, playCount = 2),
                DayPlayStat(dayStartMs = day2, listenedMs = 400L, playCount = 8),
            ),
        )
        assertNull(cells[0].dayStartMs)
        assertTrue(cells[1].hasNote)
        assertEquals(100f / 400f, cells[1].intensity, 0.001f)
        assertEquals(1f, cells[2].intensity, 0.001f)
        // 无数据日如实为空
        assertTrue(!cells[3].hasData)
        assertEquals(0f, cells[3].intensity, 0f)
    }

    @Test
    fun moodCalendar_noteValenceNullWithoutKeywordHits() {
        assertNull(MoodCalendar.noteValence(""))
        assertNull(MoodCalendar.noteValence("今天去了超市买了牛奶"))
        val bright = MoodCalendar.noteValence("今天很开心很幸福")
        assertTrue(bright != null && bright > 0f)
    }

    // -------------------------------------------------------- 歌单封面裁剪

    @Test
    fun crop_squareStaysInsideAndPansClamp() {
        val center = PlaylistCoverCrop.square(1600, 900, zoom = 1f, panX = 0f, panY = 0f)
        assertEquals(900, center.size)
        assertEquals((1600 - 900) / 2, center.left)
        assertEquals(0, center.top)

        val right = PlaylistCoverCrop.square(1600, 900, zoom = 1f, panX = 5f, panY = 0f)
        assertEquals(1600 - 900, right.left)

        val zoomed = PlaylistCoverCrop.square(1000, 1000, zoom = 2f, panX = 0f, panY = 0f)
        assertEquals(500, zoomed.size)
        assertEquals(250, zoomed.left)
    }

    @Test
    fun crop_sampleSizeIsPowerOfTwo() {
        assertEquals(1, PlaylistCoverCrop.sampleSize(800, 600, 1600))
        val sample = PlaylistCoverCrop.sampleSize(8000, 6000, 1600)
        assertTrue(sample >= 2)
        assertTrue(8000 / sample < 1600 * 2)
        assertEquals(1, PlaylistCoverCrop.sampleSize(0, 0, 1600))
    }
}
