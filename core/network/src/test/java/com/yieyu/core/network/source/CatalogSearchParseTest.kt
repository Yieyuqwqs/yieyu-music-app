package com.yieyu.core.network.source

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 目录搜索解析：JSON 形态取自 2026-12-14 实抓的网易云公开搜索响应
 * （scripts/fixtures/netease_search_type*.json 裁剪），不是编造字段。
 */
class CatalogSearchParseTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun obj(text: String) = json.parseToJsonElement(text).jsonObject

    @Test
    fun parseAlbumSearch_mapsRealShapeAndDerivesHasNextFromTotal() {
        val body = obj(
            """
            {"result":{"albumCount":592,"albums":[
              {"name":"Partners 拍档","id":18909,"size":13,
               "picUrl":"http://p1.music.126.net/a.jpg","publishTime":1019750400000,
               "artist":{"name":"周杰伦","id":6452}}
            ]},"code":200}
            """.trimIndent(),
        )

        val page = parseAlbumSearch(body, page = 1, pageSize = 24)

        assertEquals(592, page.total)
        assertTrue(page.hasNext)
        val album = page.items.single()
        assertEquals("18909", album.id)
        assertEquals("周杰伦", album.artist)
        assertEquals("6452", album.artistId)
        assertEquals(13, album.songCount)
        assertEquals("2002", album.publishYear)
        assertTrue(album.coverUrl!!.startsWith("https://"))
    }

    @Test
    fun parseAlbumSearch_lastPageHasNoNext() {
        val body = obj(
            """{"result":{"albumCount":24,"albums":[
              {"name":"甲","id":1,"size":1,"artist":{"name":"乙","id":2}}
            ]},"code":200}""",
        )

        assertFalse(parseAlbumSearch(body, page = 1, pageSize = 24).hasNext)
    }

    @Test
    fun parseArtistSearch_mapsRealShape() {
        val body = obj(
            """
            {"result":{"hasMore":true,"artistCount":83,"artists":[
              {"id":6452,"name":"周杰伦","picUrl":"https://p1.music.126.net/b.jpg",
               "alias":["Jay Chou","周董"],"albumSize":46,"musicSize":591}
            ]},"code":200}
            """.trimIndent(),
        )

        val page = parseArtistSearch(body, page = 1, pageSize = 24)

        assertEquals(83, page.total)
        assertTrue(page.hasNext)
        val artist = page.items.single()
        assertEquals("6452", artist.id)
        assertEquals(46, artist.albumCount)
        assertEquals(591, artist.songCount)
        assertEquals(listOf("Jay Chou", "周董"), artist.aliases)
    }

    @Test
    fun parsePlaylistSearch_mapsRealShape() {
        val body = obj(
            """
            {"result":{"hasMore":true,"playlistCount":465,"playlists":[
              {"id":6792103822,"name":"周杰伦-Jay 『网易云精选』",
               "coverImgUrl":"http://p1.music.126.net/c.jpg",
               "creator":{"nickname":"Buradarrr"},"trackCount":145,
               "playCount":35691896,"description":"精选"}
            ]},"code":200}
            """.trimIndent(),
        )

        val page = parsePlaylistSearch(body, page = 1, pageSize = 24)

        assertEquals(465, page.total)
        assertTrue(page.hasNext)
        val playlist = page.items.single()
        assertEquals("6792103822", playlist.id)
        assertEquals(145, playlist.trackCount)
        assertEquals("Buradarrr", playlist.creator)
        assertTrue(playlist.coverUrl!!.startsWith("https://"))
    }

    @Test
    fun parseSearch_feeBecomesTag() {
        val body = obj(
            """
            {"result":{"songCount":327,"hasMore":true,"songs":[
              {"id":26598946,"name":"山丘","fee":1,"duration":405800,
               "artists":[{"name":"李宗盛","id":3683}],
               "album":{"name":"山丘","id":2532111,"publishTime":1380297600000}},
              {"id":1,"name":"免费歌","fee":0,"duration":1000,
               "artists":[{"name":"某人","id":2}],"album":{"name":"专辑","id":3}}
            ]},"code":200}
            """.trimIndent(),
        )

        val page = parseSearch(body)

        assertEquals(listOf("VIP"), page.songs[0].tags)
        assertTrue(page.songs[1].tags.isEmpty())
    }

    @Test
    fun parseCatalogSearch_missingResultIsEmptyPage() {
        val body = obj("""{"code":200}""")

        assertTrue(parseAlbumSearch(body, 1, 24).items.isEmpty())
        assertTrue(parseArtistSearch(body, 1, 24).items.isEmpty())
        assertTrue(parsePlaylistSearch(body, 1, 24).items.isEmpty())
        assertFalse(parsePlaylistSearch(body, 1, 24).hasNext)
    }
}
