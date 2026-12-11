package com.yieyu.core.network.source

import com.yieyu.core.domain.repository.MusicPlatform
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QQ 歌单 cdinfo 解析。样本结构来自 2026-12-11 匿名实测响应（已脱敏：
 * 歌单名/昵称/曲目均为虚构，字段形态与真实响应一致）。
 */
class QqPlaylistParseTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun parse_realShapeSample() {
        val root = json.parseToJsonElement(
            """
            {
              "code": 0,
              "subcode": 0,
              "cdlist": [{
                "disstid": "7011264340",
                "dissname": "示例歌单",
                "nickname": "示例用户",
                "songnum": 76,
                "logo": "http://qpic.y.qq.com/music_cover/EXAMPLE/300?n=1",
                "songlist": [
                  {
                    "mid": "004EALe94Pdesa",
                    "name": "示例歌曲",
                    "interval": 156,
                    "singer": [
                      {"id": 1, "mid": "001S3nUW4IwXsH", "name": "歌手甲"},
                      {"id": 0, "mid": "", "name": "歌手乙"}
                    ],
                    "album": {"id": 2, "mid": "002MWx8X1YOeA0", "name": "示例专辑"}
                  },
                  {
                    "mid": "0030xrJc2kzuud",
                    "name": "无专辑的歌",
                    "interval": 80,
                    "singer": [{"id": 0, "mid": "0035kILA0ydw3j", "name": "歌手丙"}],
                    "album": {"id": 0, "mid": "", "name": ""}
                  },
                  {"name": "没有 mid 的条目应被丢弃", "interval": 10, "singer": [], "album": {}}
                ]
              }]
            }
            """.trimIndent(),
        ).jsonObject

        val page = parseQqPlaylistPage(root)!!
        assertEquals("示例歌单", page.name)
        assertEquals("示例用户", page.creator)
        assertEquals(76, page.declaredTrackCount)
        assertEquals(3, page.rawSongCount)
        assertEquals(2, page.songs.size)

        val first = page.songs[0]
        assertEquals("004EALe94Pdesa", first.id)
        assertEquals(MusicPlatform.QQ, first.source)
        assertEquals("歌手甲/歌手乙", first.artist)
        assertEquals("示例专辑", first.album)
        assertEquals(156_000L, first.durationMs)
        assertTrue(first.coverUrl!!.contains("002MWx8X1YOeA0"))
        assertTrue(page.coverUrl!!.startsWith("https://"))

        // 无专辑 mid：封面留空不编造
        assertNull(page.songs[1].coverUrl)
        assertNull(page.songs[1].album)
    }

    @Test
    fun parse_notFoundReturnsNull() {
        // 实测不存在的 id：code=10、cdlist 为空
        val root = json.parseToJsonElement(
            """{"code": 10, "subcode": 0, "cdnum": 0, "cdlist": []}""",
        ).jsonObject
        assertNull(parseQqPlaylistPage(root))
    }
}
