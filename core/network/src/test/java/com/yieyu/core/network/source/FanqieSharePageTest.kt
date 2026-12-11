package com.yieyu.core.network.source

import com.yieyu.core.domain.repository.MusicPlatform
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * fixture 按 2026-12-12 公开实测的 music-share SSR 结构造
 * （字段名/嵌套层级与真实页面一致，值是样本歌曲的公开元数据）。
 */
class FanqieSharePageTest {

    private val json = Json { ignoreUnknownKeys = true }

    private val routerHtml = """
        <html><head>
        <meta data-react-helmet="true" name="og:type" content="audio"/>
        <meta data-react-helmet="true" name="og:title" content="爱我的人和我爱的人"/>
        <meta data-react-helmet="true" name="og:description" content="游鸿明"/>
        </head><body>
        <script nonce="argus-csp-token">window._ROUTER_DATA = {"loaderData":{"music-share_layout":null,"music-share_page":{"pageData":{"can_share":true,"api_book_info":{"author":"游鸿明","id":"7276614633824193547","name":"爱我的人和我爱的人","audio_thumb_uri":"https://p3-novelfm-sign.novelfmpic.com/novel-pic/abc~tplv-share-cover:440:440.webp","common_book_info":{"album_title":"恋上一个人"},"book_id":"7276614633824193547","book_name":"爱我的人和我爱的人"},"recommend_books":[]}}}}</script>
        </body></html>
    """.trimIndent()

    @Test
    fun parseRouterData_extractsMetadata() {
        val song = FanqieSharePageParser.parse(routerHtml, json)
        assertEquals("7276614633824193547", song?.id)
        assertEquals("爱我的人和我爱的人", song?.title)
        assertEquals("游鸿明", song?.artist)
        assertEquals("恋上一个人", song?.album)
        assertEquals(MusicPlatform.FANQIE, song?.source)
        // 分享页没有时长：如实为 0，换源匹配按未校验时长降级
        assertEquals(0L, song?.durationMs)
    }

    @Test
    fun parseOgFallback_whenNoRouterData() {
        val html = """
            <html><head>
            <meta data-react-helmet="true" name="og:title" content="一个人的精彩"/>
            <meta data-react-helmet="true" name="og:description" content="萧亚轩"/>
            <meta data-react-helmet="true" name="og:image" content="http://p9-novelfm-sign.novelfmpic.com/novel-pic/x.webp?a=1&amp;b=2"/>
            </head><body></body></html>
        """.trimIndent()
        val song = FanqieSharePageParser.parse(html, json)
        assertEquals("一个人的精彩", song?.title)
        assertEquals("萧亚轩", song?.artist)
        assertEquals(
            "http://p9-novelfm-sign.novelfmpic.com/novel-pic/x.webp?a=1&b=2",
            song?.coverUrl,
        )
    }

    @Test
    fun parse_noMetadata_returnsNull() {
        assertNull(FanqieSharePageParser.parse("<html><body>活动页</body></html>", json))
        // 有 _ROUTER_DATA 但不是 music-share（歌单/活动页）：不拿推荐冒充
        val other = """<script>window._ROUTER_DATA = {"loaderData":{"layout":null,"page":{}}}</script>"""
        assertNull(FanqieSharePageParser.parse(other, json))
    }
}
