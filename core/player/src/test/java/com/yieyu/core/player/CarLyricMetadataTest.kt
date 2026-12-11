package com.yieyu.core.player

import androidx.media3.common.MediaMetadata
import com.yieyu.core.domain.repository.CarLyricMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class CarLyricMetadataTest {

    private val base: MediaMetadata = MediaMetadata.Builder()
        .setTitle("歌名")
        .setArtist("歌手")
        .setAlbumTitle("专辑")
        .build()

    @Test
    fun titleMode_lyricTakesTitleSongMovesDown() {
        val out = CarLyricMetadataPlayer.applyCarLyric(base, CarLyricMode.TITLE, "这一句歌词")
        assertEquals("这一句歌词", out.title.toString())
        assertEquals("这一句歌词", out.displayTitle.toString())
        assertEquals("歌名", out.artist.toString())
        assertEquals("歌手", out.albumTitle.toString())
    }

    @Test
    fun subtitleMode_keepsSongTitleLyricAsArtist() {
        val out = CarLyricMetadataPlayer.applyCarLyric(base, CarLyricMode.SUBTITLE, "这一句歌词")
        assertEquals("歌名", out.title.toString())
        assertEquals("这一句歌词", out.artist.toString())
        assertEquals("这一句歌词", out.subtitle.toString())
        assertEquals("歌手", out.albumTitle.toString())
    }

    @Test
    fun offOrBlankLine_returnsBaseUntouched() {
        assertSame(base, CarLyricMetadataPlayer.applyCarLyric(base, CarLyricMode.OFF, "歌词"))
        assertSame(base, CarLyricMetadataPlayer.applyCarLyric(base, CarLyricMode.TITLE, "  "))
    }
}
