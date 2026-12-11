package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistShareCodecTest {

    private fun playlist(songs: List<Song>, name: String = "夜跑歌单") = UserPlaylist(
        id = "p1",
        name = name,
        createdAt = 1L,
        songs = songs,
    )

    @Test
    fun roundTrip_keepsCrossPlatformRefs() {
        val songs = listOf(
            Song(
                id = "123", title = "晴天", artist = "周杰伦", album = "叶惠美",
                durationMs = 269_000L, artistId = "6452", albumId = "34209",
                source = MusicPlatform.NETEASE,
            ),
            Song(
                id = "001abcXYZ", title = "Song\tWith\tTabs", artist = "A/B",
                durationMs = 180_000L, source = MusicPlatform.QQ,
            ),
            Song(id = "BV1xx", title = "视频音频", artist = "UP主", source = MusicPlatform.BILIBILI),
        )
        val encoded = PlaylistShareCodec.encode(playlist(songs))
        assertTrue(encoded.code.startsWith(PlaylistShareCodec.PREFIX))
        assertEquals(songs.size, encoded.songCount)
        assertEquals(0, encoded.skippedLocalCount)
        assertTrue(encoded.fitsQr)

        val decoded = PlaylistShareCodec.decode(encoded.code)!!
        assertEquals("夜跑歌单", decoded.name)
        assertEquals(0, decoded.skippedCount)
        assertEquals(songs.size, decoded.songs.size)
        assertEquals(MusicPlatform.NETEASE, decoded.songs[0].source)
        assertEquals("6452", decoded.songs[0].artistId)
        assertEquals(269_000L, decoded.songs[0].durationMs)
        // 字段里的 TAB 被清洗成空格，不破坏行式结构
        assertEquals("Song With Tabs", decoded.songs[1].title)
        assertEquals(MusicPlatform.BILIBILI, decoded.songs[2].source)
    }

    @Test
    fun localSongs_skippedAndCounted() {
        val songs = listOf(
            Song(id = "1", title = "在线歌", artist = "甲"),
            Song(id = "local:content://media/9", title = "本地歌", artist = "乙"),
        )
        val encoded = PlaylistShareCodec.encode(playlist(songs))
        assertEquals(1, encoded.songCount)
        assertEquals(1, encoded.skippedLocalCount)
        val decoded = PlaylistShareCodec.decode(encoded.code)!!
        assertEquals(listOf("在线歌"), decoded.songs.map { it.title })
    }

    @Test
    fun decode_findsCodeInsideShareText() {
        val encoded = PlaylistShareCodec.encode(
            playlist(listOf(Song(id = "7", title = "歌", artist = "人"))),
        )
        val text = "我分享了一个歌单给你，复制这段打开夜雨音乐导入：${encoded.code} 快听听"
        assertTrue(PlaylistShareCodec.containsCode(text))
        assertEquals("歌", PlaylistShareCodec.decode(text)!!.songs[0].title)
    }

    @Test
    fun decode_rejectsTamperedOrTruncated() {
        val encoded = PlaylistShareCodec.encode(
            playlist(listOf(Song(id = "7", title = "歌", artist = "人"))),
        )
        // 截断：校验/解压任一关都过不了
        assertNull(PlaylistShareCodec.decode(encoded.code.dropLast(6)))
        // 改一个字符：CRC 校验拒绝，不导入残缺歌单
        val payload = encoded.code.removePrefix(PlaylistShareCodec.PREFIX)
        val flipped = if (payload[4] == 'A') 'B' else 'A'
        val tampered = PlaylistShareCodec.PREFIX +
            payload.substring(0, 4) + flipped + payload.substring(5)
        assertNull(PlaylistShareCodec.decode(tampered))
        // 不是分享码的文本
        assertNull(PlaylistShareCodec.decode("https://music.163.com/playlist?id=1"))
        assertNull(PlaylistShareCodec.decode(""))
        assertFalse(PlaylistShareCodec.containsCode("随便一段话"))
    }

    @Test
    fun decode_dedupesSamePlatformSameId() {
        val song = Song(id = "9", title = "重复", artist = "甲")
        val encoded = PlaylistShareCodec.encode(playlist(listOf(song, song)))
        val decoded = PlaylistShareCodec.decode(encoded.code)!!
        assertEquals(1, decoded.songs.size)
        assertEquals(1, decoded.skippedCount)
    }

    @Test
    fun largePlaylist_codeExceedsQrCapacity() {
        val songs = (1..200).map { i ->
            Song(
                id = "song-$i-${"x".repeat(20)}",
                title = "第${i}首歌的名字比较长一些",
                artist = "歌手$i",
                album = "专辑$i",
                durationMs = 200_000L,
            )
        }
        val encoded = PlaylistShareCodec.encode(playlist(songs))
        assertFalse(encoded.fitsQr)
        // 文本码本身仍可完整导入
        assertEquals(songs.size, PlaylistShareCodec.decode(encoded.code)!!.songs.size)
    }
}
