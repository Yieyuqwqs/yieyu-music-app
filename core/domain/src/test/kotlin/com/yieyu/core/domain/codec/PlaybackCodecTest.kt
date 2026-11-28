package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackCodecTest {

    @Test
    fun roundTrip_keepsAllFields() {
        val songs = listOf(
            song("1", "夜航星", "示例乐队", "示例专辑", "https://img/1.jpg", 212_000L),
            song("2", "海边的旧唱片", "Mock Player", null, null, 236_000L),
        )

        val decoded = PlaybackCodec.decodeQueue(PlaybackCodec.encodeQueue(songs))

        assertEquals(songs, decoded)
    }

    @Test
    fun roundTrip_handlesNullAlbumAndCover() {
        val song = song("9", "无封面", "artist", null, null, 1_000L)
        val decoded = PlaybackCodec.decodeQueue(PlaybackCodec.encodeQueue(listOf(song)))

        assertEquals(1, decoded.size)
        assertNull(decoded[0].album)
        assertNull(decoded[0].coverUrl)
    }

    @Test
    fun roundTrip_escapesDelimitersAndBackslashes() {
        val tricky = song(
            id = "a\u001Fb",
            title = "标题带\\反斜杠\u001E记录分隔",
            artist = "artist",
            album = "album",
            coverUrl = "https://x/y.jpg",
            durationMs = 5L,
        )

        val decoded = PlaybackCodec.decodeQueue(PlaybackCodec.encodeQueue(listOf(tricky)))

        assertEquals(1, decoded.size)
        assertEquals(tricky, decoded[0])
    }

    @Test
    fun decode_blank_returnsEmpty() {
        assertTrue(PlaybackCodec.decodeQueue(null).isEmpty())
        assertTrue(PlaybackCodec.decodeQueue("").isEmpty())
        assertTrue(PlaybackCodec.decodeQueue("   ").isEmpty())
    }

    @Test
    fun decode_skipsMalformedRecords() {
        val good = PlaybackCodec.encodeQueue(listOf(song("1", "ok", "a", null, null, 1L)))
        // 记录分隔符是 0x1E；字段不足的脏记录应被丢弃
        val decoded = PlaybackCodec.decodeQueue("only\u001Ftwo" + "\u001E" + good)

        assertEquals(1, decoded.size)
        assertEquals("1", decoded[0].id)
    }

    @Test
    fun encode_preservesOrder() {
        val songs = listOf(
            song("1", "one", "a", null, null, 1L),
            song("2", "two", "a", null, null, 2L),
            song("3", "three", "a", null, null, 3L),
        )

        assertEquals(listOf("1", "2", "3"), PlaybackCodec.decodeQueue(PlaybackCodec.encodeQueue(songs)).map { it.id })
    }

    private fun song(
        id: String,
        title: String,
        artist: String,
        album: String?,
        coverUrl: String?,
        durationMs: Long,
    ) = Song(id, title, artist, album, coverUrl, durationMs)
}
