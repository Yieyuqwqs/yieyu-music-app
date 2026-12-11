package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareImportLinkTest {

    @Test
    fun fanqieShareText_parsed() {
        // 真实分享文案形态（2026-12-12 公开实测样本）
        val text = "【音乐《爱我的人和我爱的人》—游鸿明】点击链接免费听" +
            "👉https://m.novelfm.com/s/tUkHy890Jgo/ €eaZHZ€MnRu99€ " +
            "复制此条消息，打开「番茄畅听APP」或「番茄音乐APP」后免费听~"
        val parsed = ShareImportLinkParser.parse(text)
        assertTrue(parsed is ShareImportLink.FanqieSong)
        parsed as ShareImportLink.FanqieSong
        assertEquals("https://m.novelfm.com/s/tUkHy890Jgo/", parsed.url)
        assertEquals("爱我的人和我爱的人", parsed.textTitle)
        assertEquals("游鸿明", parsed.textArtist)
    }

    @Test
    fun fanqieBareLink_parsedWithoutText() {
        val parsed = ShareImportLinkParser.parse("https://m.novelfm.com/s/777J7K2vZH4/")
        assertTrue(parsed is ShareImportLink.FanqieSong)
        parsed as ShareImportLink.FanqieSong
        assertEquals(null, parsed.textTitle)
        assertEquals(null, parsed.textArtist)
    }

    @Test
    fun fanqieLandingPage_parsed() {
        val parsed = ShareImportLinkParser.parse(
            "https://m.changdunovel.com/ug-ssr/pages/music-share?book_id=123&share_id=abc",
        )
        assertTrue(parsed is ShareImportLink.FanqieSong)
    }

    @Test
    fun playlistAndOtherLinks_notShareSong() {
        assertEquals(
            ShareImportLink.NotShareSong,
            ShareImportLinkParser.parse("https://music.163.com/#/playlist?id=3778678"),
        )
        assertEquals(
            ShareImportLink.NotShareSong,
            ShareImportLinkParser.parse("https://example.com/s/abc/"),
        )
        assertEquals(ShareImportLink.NotShareSong, ShareImportLinkParser.parse(""))
        assertEquals(ShareImportLink.NotShareSong, ShareImportLinkParser.parse("随便一段话"))
    }

    @Test
    fun lookalikeHost_rejected() {
        // 仿冒域名不能进分享导入（数据层还会再验一次白名单）
        assertEquals(
            ShareImportLink.NotShareSong,
            ShareImportLinkParser.parse("https://m.novelfm.com.evil.example/s/abc/"),
        )
        assertTrue(!ShareImportLinkParser.isFanqieHost("novelfm.com.evil.example"))
        assertTrue(ShareImportLinkParser.isFanqieHost("m.novelfm.com"))
        assertTrue(ShareImportLinkParser.isFanqieHost("m.changdunovel.com"))
    }
}
