package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 列表多选纯逻辑 + 歌单封面派生：选中集只存身份键，列表刷新后失效项自动剔除，
 * 批量操作顺序与用户看到的一致；自定义封面优先于首曲封面。
 */
class SongSelectionTest {

    private fun song(id: String, source: MusicPlatform = MusicPlatform.NETEASE) =
        Song(id = id, title = "歌$id", artist = "歌手", source = source)

    @Test
    fun toggle_addsThenRemovesAndPlatformsAreDistinct() {
        val netease = song("1")
        val qqSameId = song("1", MusicPlatform.QQ)
        var selected = SongSelection.toggle(emptySet(), netease)
        selected = SongSelection.toggle(selected, qqSameId)
        assertEquals(2, selected.size)
        selected = SongSelection.toggle(selected, netease)
        assertEquals(setOf(SongSelection.keyOf(qqSameId)), selected)
    }

    @Test
    fun prune_dropsSongsNoLongerInList() {
        val songs = listOf(song("1"), song("2"), song("3"))
        val selected = SongSelection.selectAll(songs)
        val pruned = SongSelection.prune(selected, listOf(song("2")))
        assertEquals(setOf(SongSelection.keyOf(song("2"))), pruned)
        assertTrue(SongSelection.prune(emptySet(), songs).isEmpty())
        assertTrue(SongSelection.prune(selected, emptyList()).isEmpty())
    }

    @Test
    fun selectedSongs_followsListOrderNotSelectionOrder() {
        val songs = listOf(song("1"), song("2"), song("3"))
        var selected = SongSelection.toggle(emptySet(), song("3"))
        selected = SongSelection.toggle(selected, song("1"))
        assertEquals(listOf("1", "3"), SongSelection.selectedSongs(songs, selected).map { it.id })
    }

    @Test
    fun selectAll_dedupesRepeatedRows() {
        val songs = listOf(song("1"), song("1"), song("2"))
        assertEquals(2, SongSelection.selectAll(songs).size)
    }

    @Test
    fun playlistCover_customFirstThenFirstSongThenNull() {
        val withCover = song("1").copy(coverUrl = "https://img.example/1.jpg")
        val custom = UserPlaylist(
            id = "p", name = "单", createdAt = 0L,
            songs = listOf(withCover), customCoverPath = "file:///data/cover.jpg",
        )
        assertEquals("file:///data/cover.jpg", custom.coverUrl)
        // 自定义封面是空白串（脏数据）时借首曲的，不显示破图
        assertEquals(
            "https://img.example/1.jpg",
            custom.copy(customCoverPath = "  ").coverUrl,
        )
        assertNull(UserPlaylist(id = "p", name = "单", createdAt = 0L).coverUrl)
    }
}
