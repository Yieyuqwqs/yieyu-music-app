package com.yieyu.core.network.library

import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.PlayRecord
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 合并逻辑的单测（P4-3 冷启动异步读盘的配套）。
 *
 * 这块要是错了后果很重：冷启动瞬间用户点了收藏，而读盘还没回来，
 * 落盘时如果用"内存优先"直接覆盖，磁盘上整个老库就没了。
 */
class LibraryMergeTest {

    private fun song(id: String) = Song(
        id = id,
        title = "t-$id",
        artist = "a",
        album = "al",
        durationMs = 1000L,
    )

    private fun playlist(id: String, name: String) = UserPlaylist(
        id = id,
        name = name,
        songIds = emptyList(),
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    @Test
    fun merge_keepsDiskFavoritesWhenMemoryOnlyHHasNewOne() {
        val disk = LibrarySnapshot(favorites = listOf(song("old")))
        val memory = LibrarySnapshot(favorites = listOf(song("new")))
        val merged = LibraryCodec.merge(disk, memory)
        assertEquals(listOf("new", "old"), merged.favorites.map { it.id })
    }

    @Test
    fun merge_prefersMemoryOrderAndSkipsDuplicates() {
        val disk = LibrarySnapshot(favorites = listOf(song("a"), song("b")))
        val memory = LibrarySnapshot(favorites = listOf(song("b")))
        val merged = LibraryCodec.merge(disk, memory)
        assertEquals(listOf("b", "a"), merged.favorites.map { it.id })
    }

    @Test
    fun merge_recentsAreSortedByTimeAndDeduplicated() {
        val now = 1_000L
        val disk = LibrarySnapshot(recents = listOf(PlayRecord(song("x"), now - 10), PlayRecord(song("y"), now - 20)))
        val memory = LibrarySnapshot(recents = listOf(PlayRecord(song("z"), now)))
        val merged = LibraryCodec.merge(disk, memory)
        assertEquals(listOf("z", "x", "y"), merged.recents.map { it.song.id })
    }

    @Test
    fun merge_playlistsUnionById() {
        val disk = LibrarySnapshot(playlists = listOf(playlist("p1", "老歌单")))
        val memory = LibrarySnapshot(playlists = listOf(playlist("p2", "新歌单")))
        val merged = LibraryCodec.merge(disk, memory)
        assertEquals(listOf("p2", "p1"), merged.playlists.map { it.id })
    }

    @Test
    fun merge_diskOnly_isUnchangedInContent() {
        val disk = LibrarySnapshot(favorites = listOf(song("a")), playlists = listOf(playlist("p", "名单")))
        val merged = LibraryCodec.merge(disk, LibrarySnapshot())
        assertTrue(merged.favorites.map { it.id } == listOf("a"))
        assertTrue(merged.playlists.map { it.id } == listOf("p"))
    }
}
