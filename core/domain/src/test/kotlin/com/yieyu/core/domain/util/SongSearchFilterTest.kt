package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.Song
import org.junit.Assert.assertEquals
import org.junit.Test

class SongSearchFilterTest {

    private val songs = listOf(
        Song(id = "1", title = "演员", artist = "薛之谦", album = "绅士"),
        Song(id = "2", title = "山丘", artist = "李宗盛", album = "山丘"),
        Song(id = "3", title = "Hello", artist = "Adele", album = "25"),
    )

    @Test
    fun chineseTitleArtistAlbumMatch() {
        assertEquals(listOf("1"), SongSearchFilter.filter(songs, "演员").map { it.id })
        assertEquals(listOf("2"), SongSearchFilter.filter(songs, "李宗").map { it.id })
        assertEquals(listOf("1"), SongSearchFilter.filter(songs, "绅士").map { it.id })
    }

    @Test
    fun pinyinFullAndInitialsMatch() {
        assertEquals(listOf("1"), SongSearchFilter.filter(songs, "yanyuan").map { it.id })
        assertEquals(listOf("1"), SongSearchFilter.filter(songs, "yy").map { it.id })
        assertEquals(listOf("2"), SongSearchFilter.filter(songs, "shanqiu").map { it.id })
    }

    @Test
    fun latinCaseInsensitiveAndEmptyQueryKeepsAll() {
        assertEquals(listOf("3"), SongSearchFilter.filter(songs, "HELLO").map { it.id })
        assertEquals(songs, SongSearchFilter.filter(songs, "  "))
        assertEquals(emptyList<Song>(), SongSearchFilter.filter(songs, "不存在的歌"))
    }
}
