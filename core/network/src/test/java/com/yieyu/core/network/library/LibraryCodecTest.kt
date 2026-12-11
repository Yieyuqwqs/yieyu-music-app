package com.yieyu.core.network.library

import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.PlayRecord
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryCodecTest {

    private fun song(id: String, source: MusicPlatform = MusicPlatform.NETEASE) = Song(
        id = id,
        title = "歌$id",
        artist = "歌手$id",
        album = "专辑$id",
        coverUrl = "https://example.com/$id.jpg",
        durationMs = 1234L,
        source = source,
    )

    // ---------- 编解码 ----------

    @Test
    fun encodeDecode_roundTripsAllFields() {
        val original = LibrarySnapshot(
            favorites = listOf(song("1"), song("2", MusicPlatform.QQ)),
            recents = listOf(PlayRecord(song("3"), 100L), PlayRecord(song("4"), 200L)),
            playlists = listOf(
                com.yieyu.core.domain.model.UserPlaylist(
                    id = "p1",
                    name = "睡前",
                    createdAt = 10L,
                    updatedAt = 20L,
                    songs = listOf(song("5")),
                ),
            ),
        )
        val decoded = LibraryCodec.decode(LibraryCodec.encode(original))

        assertEquals(2, decoded.favorites.size)
        assertEquals("2", decoded.favorites[1].id)
        // 平台必须原样带回来：QQ 的 songmid 和网易云的 id 不是一回事
        assertEquals(MusicPlatform.QQ, decoded.favorites[1].source)
        assertEquals(2, decoded.recents.size)
        // 最近播放统一按时间倒序：song4 是 200ms，应该排在 song3 的 100ms 前面
        assertEquals(listOf("4", "3"), decoded.recents.map { it.song.id })
        assertEquals(200L, decoded.recents[0].playedAt)
        assertEquals(1, decoded.playlists.size)
        assertEquals("睡前", decoded.playlists[0].name)
        assertEquals(listOf("5"), decoded.playlists[0].songs.map { it.id })
    }

    /** 专辑/歌手 id 进收藏后必须还在，否则收藏页点不进详情 */
    @Test
    fun encodeDecode_keepsAlbumAndArtistIds() {
        val original = LibrarySnapshot(
            favorites = listOf(
                song("1").copy(albumId = "101", artistId = "11"),
            ),
        )
        val decoded = LibraryCodec.decode(LibraryCodec.encode(original))

        assertEquals("101", decoded.favorites[0].albumId)
        assertEquals("11", decoded.favorites[0].artistId)
    }

    /** 老版本 JSON 没有 albumId/artistId：照常解，id 留空靠名字降级 */
    @Test
    fun decode_legacyJsonWithoutIds_stillLoads() {
        val legacy = """
            {"version":1,"favorites":[{"id":"1","title":"夜航星","artist":"乐队",
             "album":"专辑","coverUrl":"https://x/y.jpg","durationMs":212000,
             "source":"netease"}],"recents":[],"playlists":[]}
        """.trimIndent()
        val decoded = LibraryCodec.decode(legacy)

        assertEquals(1, decoded.favorites.size)
        assertEquals("夜航星", decoded.favorites[0].title)
        assertNull(decoded.favorites[0].albumId)
        assertNull(decoded.favorites[0].artistId)
    }

    @Test
    fun decode_badInputFallsBackToEmpty() {
        assertEquals(LibrarySnapshot(), LibraryCodec.decode(null))
        assertEquals(LibrarySnapshot(), LibraryCodec.decode(""))
        assertEquals(LibrarySnapshot(), LibraryCodec.decode("   "))
        assertEquals(LibrarySnapshot(), LibraryCodec.decode("{不是json}"))
        assertEquals(LibrarySnapshot(), LibraryCodec.decode("[]"))
    }

    @Test
    fun decode_ignoresUnknownFieldsAndDefaultsMissing() {
        val raw = """
            {"version":1,"favorites":[{"id":"9","title":"t","artist":"a","未来字段":"x"}],"unknownTop":1}
        """.trimIndent()
        val decoded = LibraryCodec.decode(raw)
        assertEquals(1, decoded.favorites.size)
        assertEquals("t", decoded.favorites[0].title)
        // 没写 source 的老数据按网易云兜底
        assertEquals(MusicPlatform.NETEASE, decoded.favorites[0].source)
        assertEquals(0L, decoded.favorites[0].durationMs)
    }

    @Test
    fun decode_newerVersionRefusedSoCallerBacksUpInsteadOfOverwriting() {
        // 版本比当前新 = 没读懂：decodeOrNull 必须回 null，存储层据此先备份原文，
        // 不能拿空库覆盖掉新版本写的数据（上面那条用例曾误用 99 当"未知字段"）
        val raw = """{"version":99,"favorites":[{"id":"9","title":"t","artist":"a"}]}"""
        assertNull(LibraryCodec.decodeOrNull(raw))
        assertEquals(LibrarySnapshot(), LibraryCodec.decode(raw))
    }

    @Test
    fun decode_unknownPlatformFallsBackToNetease() {
        val raw = """{"favorites":[{"id":"1","title":"t","artist":"a","source":"火星音乐"}]}"""
        assertEquals(MusicPlatform.NETEASE, LibraryCodec.decode(raw).favorites[0].source)
    }

    @Test
    fun decode_dropsBlankIdsAndNames() {
        val raw = """
            {"favorites":[{"id":"","title":"t","artist":"a"}],
             "playlists":[{"id":"p","name":"   ","songs":[]},{"id":"","name":"x","songs":[]}]}
        """.trimIndent()
        val decoded = LibraryCodec.decode(raw)
        assertTrue(decoded.favorites.isEmpty())
        assertTrue(decoded.playlists.isEmpty())
    }

    // ---------- 收藏 ----------

    @Test
    fun toggleFavorite_isSwitchAndNewFirst() {
        var list = LibraryCodec.toggleFavorite(emptyList(), song("1"))
        list = LibraryCodec.toggleFavorite(list, song("2"))
        assertEquals(listOf("2", "1"), list.map { it.id })

        list = LibraryCodec.toggleFavorite(list, song("2"))
        assertEquals(listOf("1"), list.map { it.id })
    }

    // ---------- 最近播放 ----------

    @Test
    fun addRecent_dedupesAndRefreshesTime() {
        var list = LibraryCodec.addRecent(emptyList(), song("1"), 100L)
        list = LibraryCodec.addRecent(list, song("2"), 200L)
        list = LibraryCodec.addRecent(list, song("1"), 300L)

        assertEquals(listOf("1", "2"), list.map { it.song.id })
        assertEquals(300L, list[0].playedAt)
        assertEquals(2, list.size)
    }

    @Test
    fun addRecent_dropsOldestBeyondLimit() {
        var list = emptyList<PlayRecord>()
        (1..5).forEach { list = LibraryCodec.addRecent(list, song(it.toString()), it.toLong(), limit = 3) }
        assertEquals(listOf("5", "4", "3"), list.map { it.song.id })
    }

    @Test
    fun sanitize_truncatesToLimits() {
        val many = (1..LibrarySnapshot.MAX_RECENTS + 50).map { PlayRecord(song(it.toString()), it.toLong()) }
        val cleaned = LibraryCodec.sanitize(LibrarySnapshot(recents = many))
        assertEquals(LibrarySnapshot.MAX_RECENTS, cleaned.recents.size)
    }

    @Test
    fun sanitize_sortsRecentsNewestFirst() {
        val shuffled = listOf(
            PlayRecord(song("a"), 100L),
            PlayRecord(song("b"), 900L),
            PlayRecord(song("c"), 500L),
        )
        val cleaned = LibraryCodec.sanitize(LibrarySnapshot(recents = shuffled))
        assertEquals(listOf("b", "c", "a"), cleaned.recents.map { it.song.id })
    }

    // ---------- 歌单 ----------

    @Test
    fun addToPlaylist_appendsAndBumpsUpdatedAt() {
        val p = LibraryCodec.newPlaylist("p1", "通勤", nowMs = 10L)
        val updated = LibraryCodec.addToPlaylist(listOf(p), "p1", song("1"), nowMs = 99L)
        assertNotNull(updated)
        assertEquals(1, updated!![0].songs.size)
        assertEquals(99L, updated[0].updatedAt)
    }

    @Test
    fun addToPlaylist_returnsNullWhenMissingOrDuplicate() {
        val p = LibraryCodec.newPlaylist("p1", "通勤", nowMs = 10L)
        assertNull(LibraryCodec.addToPlaylist(emptyList(), "p1", song("1"), 1L))
        assertNull(LibraryCodec.addToPlaylist(listOf(p), "不存在", song("1"), 1L))

        val once = LibraryCodec.addToPlaylist(listOf(p), "p1", song("1"), 1L)!!
        assertNull(LibraryCodec.addToPlaylist(once, "p1", song("1"), 2L))
    }

    @Test
    fun addAllToPlaylist_dedupesAndAppends() {
        val p = LibraryCodec.newPlaylist("p1", "整单", 1L).copy(songs = listOf(song("1")))
        val result = LibraryCodec.addAllToPlaylist(
            listOf(p),
            "p1",
            listOf(song("1"), song("2"), song("3")),
            nowMs = 9L,
        )!!
        // 已有 song1 不重复加；2、3 按顺序追加
        assertEquals(listOf("1", "2", "3"), result[0].songs.map { it.id })
        assertEquals(9L, result[0].updatedAt)

        // 歌单不存在返回 null
        assertNull(LibraryCodec.addAllToPlaylist(emptyList(), "nope", listOf(song("1")), 1L))
    }

    @Test
    fun removeFromPlaylist_onlyTouchesTarget() {
        val a = LibraryCodec.newPlaylist("a", "A", 1L).copy(songs = listOf(song("1"), song("2")))
        val b = LibraryCodec.newPlaylist("b", "B", 1L).copy(songs = listOf(song("1")))

        val result = LibraryCodec.removeFromPlaylist(listOf(a, b), "a", "1", 5L)
        assertEquals(listOf("2"), result[0].songs.map { it.id })
        assertEquals(listOf("1"), result[1].songs.map { it.id })
    }

    @Test
    fun renamePlaylist_trimsAndIgnoresBlank() {
        val p = LibraryCodec.newPlaylist("p1", "旧名", 1L)
        val renamed = LibraryCodec.renamePlaylist(listOf(p), "p1", "  新名  ", 2L)
        assertEquals("新名", renamed[0].name)

        val ignored = LibraryCodec.renamePlaylist(listOf(p), "p1", "   ", 3L)
        assertEquals("旧名", ignored[0].name)
    }

    @Test
    fun deletePlaylist_onlyRemovesTarget() {
        val a = LibraryCodec.newPlaylist("a", "A", 1L)
        val b = LibraryCodec.newPlaylist("b", "B", 1L)
        assertEquals(listOf("b"), LibraryCodec.deletePlaylist(listOf(a, b), "a").map { it.id })
    }

    // ---------- 最近播放删除/清空 ----------

    @Test
    fun removeRecent_onlyRemovesSamePlatformSameId() {
        val recents = listOf(
            PlayRecord(song("1", MusicPlatform.NETEASE), 300L),
            PlayRecord(song("1", MusicPlatform.QQ), 200L),
            PlayRecord(song("2", MusicPlatform.NETEASE), 100L),
        )
        val result = LibraryCodec.removeRecent(recents, song("1", MusicPlatform.NETEASE))
        // 同 id 的 QQ 那条不能被误伤
        assertEquals(
            listOf(MusicPlatform.QQ to "1", MusicPlatform.NETEASE to "2"),
            result.map { it.song.source to it.song.id },
        )
    }

    @Test
    fun removeRecent_missingSong_keepsList() {
        val recents = listOf(PlayRecord(song("1"), 100L))
        assertEquals(recents, LibraryCodec.removeRecent(recents, song("9")))
    }

    @Test
    fun clearRecents_emptiesOnlyRecents() {
        val snapshot = LibrarySnapshot(
            favorites = listOf(song("1")),
            recents = listOf(PlayRecord(song("2"), 100L)),
        )
        val cleared = snapshot.copy(recents = LibraryCodec.clearRecents())
        assertTrue(cleared.recents.isEmpty())
        assertEquals(1, cleared.favorites.size)
        // 清空后编解码往返仍为空（落盘真删，不是界面藏起来）
        assertTrue(LibraryCodec.decode(LibraryCodec.encode(cleared)).recents.isEmpty())
    }

    @Test
    fun removeRecent_survivesEncodeDecode_noResurrection() {
        val recents = listOf(
            PlayRecord(song("1"), 200L),
            PlayRecord(song("2"), 100L),
        )
        val afterRemove = LibrarySnapshot(
            recents = LibraryCodec.removeRecent(recents, song("1")),
        )
        val decoded = LibraryCodec.decode(LibraryCodec.encode(afterRemove))
        assertEquals(listOf("2"), decoded.recents.map { it.song.id })
    }

    @Test
    fun playlist_coverFallsBackToFirstSong() {
        val p = LibraryCodec.newPlaylist("p1", "封面", 1L).copy(songs = listOf(song("7")))
        assertEquals("https://example.com/7.jpg", p.coverUrl)
        assertNull(LibraryCodec.newPlaylist("p2", "空", 1L).coverUrl)
    }

    @Test
    fun playlist_customCoverSurvivesEncodeDecode_andClearsToDefault() {
        val base = LibraryCodec.newPlaylist("p1", "封面", 1L)
            .copy(songs = listOf(song("7")))
        val withCover = LibraryCodec.setPlaylistCover(
            listOf(base), "p1", "file:///data/cover.jpg", 2L,
        )
        assertEquals("file:///data/cover.jpg", withCover[0].coverUrl)
        val decoded = LibraryCodec.decode(
            LibraryCodec.encode(LibrarySnapshot(playlists = withCover)),
        )
        assertEquals("file:///data/cover.jpg", decoded.playlists[0].customCoverPath)
        // 恢复默认：清掉路径后回到首曲封面
        val cleared = LibraryCodec.setPlaylistCover(withCover, "p1", null, 3L)
        assertNull(cleared[0].customCoverPath)
        assertEquals("https://example.com/7.jpg", cleared[0].coverUrl)
    }
}
