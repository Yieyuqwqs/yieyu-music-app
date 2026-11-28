package com.yieyu.core.network.model

import com.yieyu.core.domain.model.AudioQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EntityMapperTest {

    @Test
    fun songEntity_mapsArtistsAlbumAndCover() {
        val entity = SongEntity(
            id = "1001",
            name = "夜航星",
            artists = listOf(ArtistEntity("a1", "A"), ArtistEntity("a2", "B")),
            album = AlbumEntity("al1", "示例专辑", "https://img/cover.jpg"),
            durationMs = 212_000L,
        )

        val song = entity.toDomain()

        assertEquals("1001", song.id)
        assertEquals("夜航星", song.title)
        assertEquals("A/B", song.artist)
        assertEquals("示例专辑", song.album)
        assertEquals("https://img/cover.jpg", song.coverUrl)
        assertEquals(212_000L, song.durationMs)
    }

    @Test
    fun songEntity_withoutAlbum_keepsNulls() {
        val song = SongEntity(id = "2", name = "无封面").toDomain()
        assertNull(song.album)
        assertNull(song.coverUrl)
        assertEquals("", song.artist)
    }

    @Test
    fun lyric_parsesAndSortsLrc() {
        val raw = """
            [00:10.50]第二句
            [00:05.00]第一句
            [00:20.5]第三句
        """.trimIndent()

        val lyric = LyricResponseEntity(raw = raw).toDomain()

        assertEquals(3, lyric.lines.size)
        assertEquals(5_000L, lyric.lines[0].timeMs)
        assertEquals("第一句", lyric.lines[0].text)
        assertEquals(10_500L, lyric.lines[1].timeMs)
        assertEquals(20_500L, lyric.lines[2].timeMs)
    }

    @Test
    fun lyric_blank_returnsEmpty() {
        assertTrue(LyricResponseEntity(raw = "  ").toDomain().lines.isEmpty())
        assertTrue(LyricResponseEntity().toDomain().lines.isEmpty())
    }

    @Test(expected = IllegalStateException::class)
    fun playUrl_blank_throws() {
        PlayUrlResponseEntity(url = "  ").toDomain(AudioQuality.HIGH)
    }

    @Test
    fun playUrl_mapsQualityAndSize() {
        val playUrl = PlayUrlResponseEntity(url = "https://a/b.mp3", size = 1024L)
            .toDomain(AudioQuality.LOSSLESS)

        assertEquals("https://a/b.mp3", playUrl.url)
        assertEquals(AudioQuality.LOSSLESS, playUrl.quality)
        assertEquals(1024L, playUrl.sizeBytes)
    }
}
