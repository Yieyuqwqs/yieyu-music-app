package com.yieyu.core.network.source

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 目录接口的解析测试。
 *
 * JSON 全部照真实响应的字段结构写（不是编的），重点是那些**真机上才会出现的坑**：
 * 空 picUrl、缺 songs 数组、老接口用 artists/album 而新接口用 ar/al。
 */
class CatalogParsingTest {

    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun playlistDetail_readsHeaderAndTrackIds() {
        val body = json(
            """
            {"code":200,"playlist":{"id":3778678,"name":"热歌榜","coverImgUrl":"https://p1.jpg",
            "description":"每周更新","trackCount":200,"playCount":34341888,
            "creator":{"nickname":"网易云音乐"},
            "tracks":[{"id":1,"name":"只回前十首"}],
            "trackIds":[{"id":11},{"id":22},{"id":33}]}}
            """.trimIndent(),
        )
        val detail = parsePlaylistDetail(body)!!
        assertEquals("3778678", detail.id)
        assertEquals("热歌榜", detail.name)
        assertEquals(200, detail.trackCount)
        assertEquals(34341888L, detail.playCount)
        assertEquals("网易云音乐", detail.creator)
        // tracks 只有 1 首，但 trackIds 才是全量——分页靠它
        assertEquals(listOf("11", "22", "33"), detail.trackIds)
    }

    @Test
    fun playlistDetail_returnsNullWhenNoPlaylist() {
        assertNull(parsePlaylistDetail(json("""{"code":404,"msg":"歌单不存在"}""")))
    }

    @Test
    fun playlistDetail_normalizesBlankCoverAndDescription() {
        val detail = parsePlaylistDetail(
            json("""{"playlist":{"id":1,"name":"x","coverImgUrl":"","description":"  "}}"""),
        )!!
        assertNull(detail.cover)
        assertNull(detail.description)
        assertTrue(detail.trackIds.isEmpty())
    }

    @Test
    fun songsByIds_readsBothFieldShapes() {
        // 老接口：artists + album；新接口：ar + al。两种都得能解析。
        val body = json(
            """
            {"songs":[
              {"id":1,"name":"老接口","artists":[{"id":11,"name":"甲"},{"id":12,"name":"乙"}],
               "album":{"id":101,"name":"专A","picUrl":"https://a.jpg"},"duration":300000},
              {"id":2,"name":"新接口","ar":[{"id":13,"name":"丙"}],
               "al":{"id":102,"name":"专B","picUrl":""},"dt":240000}
            ]}
            """.trimIndent(),
        )
        val songs = parseSongsByIds(body)
        assertEquals(2, songs.size)
        assertEquals("甲/乙", songs[0].artist)
        assertEquals("11", songs[0].artistId)
        assertEquals("101", songs[0].albumId)
        assertEquals("13", songs[1].artistId)
        assertEquals("102", songs[1].albumId)
        assertEquals("专A", songs[0].album)
        assertEquals("https://a.jpg", songs[0].cover)
        assertEquals(300000L, songs[0].durationMs)
        assertEquals("丙", songs[1].artist)
        // 空字符串封面要变成 null：不然 Coil 会拿空串去请求
        assertNull(songs[1].cover)
        assertEquals(240000L, songs[1].durationMs)
    }

    @Test
    fun songsByIds_toleratesMissingSongsArray() {
        assertTrue(parseSongsByIds(json("""{"code":200}""")).isEmpty())
        assertTrue(parseSongsByIds(json("""{"songs":[]}""")).isEmpty())
    }

    @Test
    fun toplists_readsIdNameCover() {
        val charts = parseToplists(
            json(
                """
                {"code":200,"list":[
                  {"id":19723756,"name":"飙升榜","coverImgUrl":"https://s.jpg","updateFrequency":"每天更新"},
                  {"id":3778678,"name":"热歌榜"}
                ]}
                """.trimIndent(),
            ),
        )
        assertEquals(2, charts.size)
        assertEquals("19723756", charts[0].id)
        assertEquals("每天更新", charts[0].updateFrequency)
        assertNull(charts[1].cover)
    }

    @Test
    fun personalized_readsNameCoverAndPlayCount() {
        val list = parsePersonalizedPlaylists(
            json(
                """
                {"code":200,"result":[
                  {"id":5269469196,"name":"喜欢 合适 在一起 是三件事","picUrl":"https://p.jpg",
                   "copywriter":"编辑推荐","playCount":34341888,"trackCount":40}
                ]}
                """.trimIndent(),
            ),
        )
        assertEquals(1, list.size)
        assertEquals("5269469196", list[0].id)
        assertEquals(34341888L, list[0].playCount)
        assertEquals(40, list[0].trackCount)
        // 推荐歌单条目没有 trackIds，进详情页时再拉
        assertTrue(list[0].trackIds.isEmpty())
    }

    @Test
    fun albumDetail_readsSongsAndYear() {
        val album = parseAlbumDetail(
            json(
                """
                {"code":200,"album":{"id":383030939,"name":"夜曲","picUrl":"https://c.jpg",
                 "artist":{"id":6452,"name":"周杰伦"},"publishTime":1561939200000,
                 "songs":[{"id":1,"name":"夜曲","ar":[{"id":6452,"name":"周杰伦"}],"dt":226000}]}}
                """.trimIndent(),
            ),
        )!!
        assertEquals("夜曲", album.name)
        assertEquals("周杰伦", album.artist)
        // 2019-07-01（UTC）→ 年份必须是 2019，不能靠"除以一年毫秒数"猜
        assertEquals("2019", album.publishYear)
        assertEquals(1, album.songs.size)
        assertEquals("周杰伦", album.songs[0].artist)
        assertEquals("6452", album.artistId)
        assertEquals("383030939", album.songs[0].albumId)
        assertEquals("6452", album.songs[0].artistId)
    }

    @Test
    fun albumDetail_readsV1TopLevelSongs() {
        // /api/v1/album 实测形态：曲目在顶层 songs、字段 ar/al
        val album = parseAlbumDetail(
            json(
                """
                {"code":200,"resourceState":true,
                 "album":{"id":21349,"name":"看我72变","picUrl":"https://c.jpg",
                  "artist":{"id":7219,"name":"蔡依林"},"publishTime":1046812800000},
                 "songs":[{"id":9,"name":"看我72变","ar":[{"id":7219,"name":"蔡依林"}],
                  "al":{"id":21349,"name":"看我72变","picUrl":"https://c.jpg"},"dt":213000}]}
                """.trimIndent(),
            ),
        )!!
        assertEquals("看我72变", album.name)
        assertEquals("7219", album.artistId)
        assertEquals(1, album.songs.size)
        assertEquals("21349", album.songs[0].albumId)
    }

    @Test
    fun artistDetail_readsHotSongs() {
        val artist = parseArtistDetail(
            json(
                """
                {"code":200,"artist":{"id":123533139,"name":"阿杰","picUrl":"https://av.jpg","albumSize":781},
                 "hotSongs":[{"id":1,"name":"三万英尺","ar":[{"name":"阿杰"}],"al":{"name":"专"},"dt":250000}]}
                """.trimIndent(),
            ),
        )!!
        assertEquals("阿杰", artist.name)
        assertEquals(781, artist.albumCount)
        assertEquals(1, artist.hotSongs.size)
        assertEquals("三万英尺", artist.hotSongs[0].name)
        // 百科字段没给时保持空/0，不编造
        assertEquals(null, artist.briefDesc)
        assertTrue(artist.aliases.isEmpty())
        assertEquals(0, artist.songCount)
    }

    @Test
    fun artistDetail_readsWikiFieldsAndRefs() {
        // 字段形态按 2026-12-12 实测 /api/v1/artist/6452
        val artist = parseArtistDetail(
            json(
                """
                {"code":200,"artist":{"id":6452,"name":"周杰伦","picUrl":"https://av.jpg",
                 "albumSize":49,"musicSize":591,"mvSize":9,
                 "briefDesc":"周杰伦（Jay Chou），华语流行乐男歌手。",
                 "alias":["Jay Chou","周董"],"trans":""},
                 "hotSongs":[{"id":1,"name":"布拉格广场",
                   "ar":[{"id":6452,"name":"周杰伦"},{"id":7214,"name":"蔡依林"}],
                   "al":{"name":"看我72变"},"dt":291000}]}
                """.trimIndent(),
            ),
        )!!
        assertEquals(591, artist.songCount)
        assertEquals(9, artist.mvCount)
        assertEquals(listOf("Jay Chou", "周董"), artist.aliases)
        assertTrue(artist.briefDesc!!.contains("Jay Chou"))
        // 合作歌手引用带 id（相似歌手派生与点进用）
        assertEquals(
            listOf("6452" to "周杰伦", "7214" to "蔡依林"),
            artist.hotSongs[0].artistRefs.map { it.id to it.name },
        )
    }

    @Test
    fun artistIntroduction_readsSections() {
        // 字段形态按 2026-12-12 实测 /api/artist/introduction?id=6452
        val sections = parseArtistIntroduction(
            json(
                """
                {"code":200,"introduction":[
                  {"ti":"主要成就","txt":"获得十五座金曲奖"},
                  {"ti":"代表作品","txt":"七里香、青花瓷"},
                  {"ti":"","txt":"无标题跳过"},
                  {"ti":"无正文","txt":"  "}]}
                """.trimIndent(),
            ),
        )
        assertEquals(listOf("主要成就", "代表作品"), sections.map { it.title })
        assertTrue(parseArtistIntroduction(json("""{"code":200}""")).isEmpty())
    }

    @Test
    fun artistAlbums_readsHotAlbumsAndFallsBackToAlbums() {
        val hot = parseArtistAlbums(
            json("""{"hotAlbums":[{"id":1,"name":"专辑A","picUrl":"https://x.jpg","publishTime":1561939200000}]}"""),
        )
        assertEquals(1, hot.size)
        assertEquals("2019", hot[0].publishYear)

        val plain = parseArtistAlbums(json("""{"albums":[{"id":2,"name":"专辑B"}]}"""))
        assertEquals("专辑B", plain[0].name)
        assertNull(plain[0].cover)

        assertTrue(parseArtistAlbums(json("""{"code":200}""")).isEmpty())
    }

    @Test
    fun hotKeywords_readsHotsFirstField_andToleratesMissing() {
        // 字段结构照 2026-12-12 匿名实测响应：result.hots[].first
        val body = json(
            """{"code":200,"result":{"hots":[
                {"first":"一眼万年","second":1,"third":null,"iconType":1},
                {"first":"后来的我们","second":1,"third":null,"iconType":1},
                {"first":"一眼万年","second":1},
                {"first":"  ","second":1}
            ]}}""",
        )
        assertEquals(listOf("一眼万年", "后来的我们"), parseHotKeywords(body))
        assertTrue(parseHotKeywords(json("""{"code":400}""")).isEmpty())
    }
}
