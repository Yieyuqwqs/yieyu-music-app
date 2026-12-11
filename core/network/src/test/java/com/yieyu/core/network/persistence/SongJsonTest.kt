package com.yieyu.core.network.persistence

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 歌曲落盘 DTO 的脏数据清洗：用户库/下载记录里一首歌坏了不能拖垮整份解码，
 * 老数据缺字段要降级（按名字搜 / 年份未知），平台代号认不出按网易云兜底。
 */
class SongJsonTest {

    @Test
    fun roundTrip_preservesAllFields() {
        val song = Song(
            id = "BV1xx411c7mD#2",
            title = "歌",
            artist = "歌手",
            album = "专辑",
            albumId = "alb1",
            artistId = "art1",
            coverUrl = "https://img.example/c.jpg",
            durationMs = 213_000L,
            source = MusicPlatform.BILIBILI,
            platformAltId = "170001",
            releaseYear = 1998,
        )
        assertEquals(song, song.toDto().toDomainOrNull())
    }

    @Test
    fun blankId_rejectedNotFatal() {
        assertNull(SongDto(id = "").toDomainOrNull())
        assertNull(SongDto(id = "   ").toDomainOrNull())
    }

    @Test
    fun dirtyFields_cleanedToDegradedValues() {
        val song = SongDto(
            id = " 123 ",
            title = "  ",
            artist = " 歌手 ",
            album = " ",
            albumId = "0",
            artistId = " ",
            coverUrl = "",
            durationMs = -5L,
            source = "netease",
            platformAltId = "0",
            releaseYear = 1800,
        ).toDomainOrNull()!!
        assertEquals("123", song.id)
        assertEquals("未命名", song.title)
        assertEquals("歌手", song.artist)
        assertNull(song.album)
        // "0" 是平台「没有 id」的占位，留着会拿 0 去查专辑/歌手/评论
        assertNull(song.albumId)
        assertNull(song.artistId)
        assertNull(song.coverUrl)
        assertEquals(0L, song.durationMs)
        assertNull(song.platformAltId)
        // 年份越界视为未知，时光机不许拿假年份分组
        assertNull(song.releaseYear)
    }

    @Test
    fun duration_clampedToOneDay() {
        val song = SongDto(id = "1", durationMs = Long.MAX_VALUE).toDomainOrNull()!!
        assertEquals(24L * 60 * 60 * 1000, song.durationMs)
    }

    @Test
    fun releaseYear_boundsInclusive() {
        assertEquals(1900, SongDto(id = "1", releaseYear = 1900).toDomainOrNull()!!.releaseYear)
        assertEquals(2100, SongDto(id = "1", releaseYear = 2100).toDomainOrNull()!!.releaseYear)
        assertNull(SongDto(id = "1", releaseYear = 2101).toDomainOrNull()!!.releaseYear)
    }

    @Test
    fun platformOf_caseInsensitiveAndFallback() {
        assertEquals(MusicPlatform.QQ, platformOf("QQ"))
        assertEquals(MusicPlatform.QQ, platformOf(" qq "))
        assertEquals(MusicPlatform.KUGOU, platformOf("kugou"))
        // 认不出的代号（老数据/未来平台）按网易云兜底，不丢歌
        assertEquals(MusicPlatform.NETEASE, platformOf("unknown-platform"))
        assertEquals(MusicPlatform.NETEASE, platformOf(""))
    }

    @Test
    fun oldDataDefaults_decodeToNeteaseSong() {
        // 老版本只存了 id/title/artist 的 DTO（其余全默认）也要能读回来
        val song = SongDto(id = "42", title = "老歌", artist = "老歌手").toDomainOrNull()!!
        assertEquals(MusicPlatform.NETEASE, song.source)
        assertEquals(0L, song.durationMs)
        assertNull(song.albumId)
        assertNull(song.releaseYear)
    }
}
