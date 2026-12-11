package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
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

    /** P0 回归：平台基因必须过一遍磁盘还在，否则冷启动恢复的队列会用错平台取链 */
    @Test
    fun roundTrip_keepsSource() {
        val songs = listOf(
            Song(id = "1", title = "夜航星", artist = "乐队", source = MusicPlatform.QQ),
            Song(id = "2", title = "海", artist = "乐队", source = MusicPlatform.KUGOU),
        )

        val decoded = PlaybackCodec.decodeQueue(PlaybackCodec.encodeQueue(songs))

        assertEquals(MusicPlatform.QQ, decoded[0].source)
        assertEquals(MusicPlatform.KUGOU, decoded[1].source)
    }

    /** 老版本写的是 6 字段记录：不能因为多了平台字段就把用户队列全丢掉 */
    @Test
    fun decode_legacySixFieldRecord_defaultsToNetease() {
        val legacy = listOf("1", "夜航星", "乐队", "专辑", "https://x/y.jpg", "212000")
            .joinToString("\u001F")

        val decoded = PlaybackCodec.decodeQueue(legacy)

        assertEquals(1, decoded.size)
        assertEquals("夜航星", decoded[0].title)
        assertEquals(MusicPlatform.NETEASE, decoded[0].source)
    }

    /** 专辑/歌手 id 必须过磁盘还在，否则冷启动恢复的队列点不进详情页 */
    @Test
    fun roundTrip_keepsAlbumAndArtistIds() {
        val songs = listOf(
            Song(
                id = "1", title = "夜航星", artist = "乐队", album = "专辑",
                source = MusicPlatform.KUWO, albumId = "101", artistId = "336",
            ),
            Song(id = "2", title = "海", artist = "乐队", source = MusicPlatform.KUGOU),
        )

        val decoded = PlaybackCodec.decodeQueue(PlaybackCodec.encodeQueue(songs))

        assertEquals(songs, decoded)
    }

    /** 老版本 7 字段记录（带平台、无 id）：照常解，id 留空靠名字降级 */
    @Test
    fun decode_legacySevenFieldRecord_idsNull() {
        val legacy = listOf("1", "夜航星", "乐队", "专辑", "https://x/y.jpg", "212000", "kuwo")
            .joinToString("\u001F")

        val decoded = PlaybackCodec.decodeQueue(legacy)

        assertEquals(1, decoded.size)
        assertEquals(MusicPlatform.KUWO, decoded[0].source)
        assertNull(decoded[0].albumId)
        assertNull(decoded[0].artistId)
    }

    /** 脏记录（id 空/时长为负）不能让整队恢复失败：丢弃或钳制后其余照常 */
    @Test
    fun decode_blankIdDropped_negativeDurationClamped() {
        val good = PlaybackCodec.encodeQueue(listOf(song("1", "ok", "a", null, null, 1L)))
        val blankId = listOf("", "无id", "歌手", "", "", "1000").joinToString("\u001F")
        val negative = listOf("2", "负时长", "歌手", "", "", "-500").joinToString("\u001F")
        val decoded = PlaybackCodec.decodeQueue(
            blankId + "\u001E" + good + "\u001E" + negative,
        )
        assertEquals(listOf("1", "2"), decoded.map { it.id })
        assertEquals(0L, decoded[1].durationMs)
    }

    private fun song(
        id: String,
        title: String,
        artist: String,
        album: String?,
        coverUrl: String?,
        durationMs: Long,
    ) = Song(
        id = id,
        title = title,
        artist = artist,
        album = album,
        coverUrl = coverUrl,
        durationMs = durationMs,
    )
}
