package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * JOOX 解析纯函数。code=-2 样本为 2026-12-12 内地出口匿名实测原文
 * （截断）；正常样本按公开 Web 客户端字段形态构造（Base64 字段），
 * 服务区真机验证前不冒充实测。
 */
class JooxProviderTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun search_regionRestricted_throwsExplicitErrorNotEmpty() {
        val text = """{"code":-2,"itemlist":[],"msg":"","sum":0,"sin":0,"ein":29}"""
        try {
            parseJooxSearch(text, json, country = "hk", loggedIn = false)
            fail("code=-2 必须抛地区受限，不能返回空列表假装无歌")
        } catch (e: SourceError) {
            assertEquals(JOOX_REGION_ERROR_CODE, e.code)
            assertTrue(e.message.contains("地区受限"))
            assertTrue(e.message.contains("code=-2"))
        }
    }

    @Test
    fun search_parsesBase64FieldsAndTotal() {
        val text = """{"code":0,"sum":42,"itemlist":[{"songid":"abc123",""" +
            """"info1":"5pm05aSp","info3":"5Y+25oOg576O","albummid":"mid1",""" +
            """"playtime":269,"singer_list":[{"id":336,"name":"5ZGo5p2w5Lym"}]}]}"""
        val page = parseJooxSearch(text, json, country = "hk", loggedIn = true)
        assertEquals(42, page.total)
        assertEquals(1, page.songs.size)
        val song = page.songs[0]
        assertEquals("abc123", song.id)
        assertEquals("晴天", song.name)
        assertEquals(listOf("周杰伦"), song.artists)
        assertEquals("336", song.artistId)
        assertEquals("叶惠美", song.album)
        assertEquals("mid1", song.albumId)
        assertEquals(269_000L, song.durationMs)
        // 搜索不保证给封面，不编造
        assertNull(song.cover)
    }

    @Test
    fun search_toleratesSingleQuotePseudoJson() {
        val text = "{'code':0,'sum':1,'itemlist':[{'songid':'x1'," +
            "'info1':'5pm05aSp','playtime':10,'singer_list':[]}]}"
        val page = parseJooxSearch(text, json, country = "hk", loggedIn = false)
        assertEquals("晴天", page.songs[0].name)
    }

    @Test
    fun country_fromRegCountryCookie_sanitized() {
        assertEquals("my", jooxCountry("wmid=1; reg_country=MY; session_key=x"))
        assertEquals("hk", jooxCountry("wmid=1; session_key=x"))
        assertEquals("hk", jooxCountry("reg_country=hk;evil"))
        assertEquals("hk", jooxCountry(null))
    }

    @Test
    fun songInfo_picksTierByRequestedQuality() {
        val text = """MusicInfoCallback({"code":0,""" +
            """"r320Url":"http://cdn.example/M800x.mp3",""" +
            """"mp3Url":"http://cdn.example/M500x.mp3"})"""
        val high = parseJooxSongInfo(text, json, AudioQuality.HIGH, "hk", loggedIn = true)
        assertEquals(AudioQuality.HIGH, high.quality)
        assertEquals("https://cdn.example/M800x.mp3", high.url)
        assertEquals("http://cdn.example/M800x.mp3", high.fallbackUrl)
        val standard =
            parseJooxSongInfo(text, json, AudioQuality.STANDARD, "hk", loggedIn = true)
        assertEquals(AudioQuality.STANDARD, standard.quality)
        assertEquals("https://cdn.example/M500x.mp3", standard.url)
    }

    @Test
    fun songInfo_regionRestrictedAndNoUrl_honestErrors() {
        try {
            parseJooxSongInfo(
                """{"code":-2}""", json, AudioQuality.HIGH, "hk", loggedIn = true,
            )
            fail("code=-2 必须抛地区受限")
        } catch (e: SourceError) {
            assertEquals(JOOX_REGION_ERROR_CODE, e.code)
        }
        try {
            parseJooxSongInfo(
                """{"code":0,"mp3Url":""}""", json, AudioQuality.HIGH, "hk",
                loggedIn = false,
            )
            fail("无直链必须报错")
        } catch (e: SourceError) {
            assertTrue(e.message.contains("登录服务区账号"))
        }
    }

    @Test
    fun songInfoUrl_carriesWmidButNeverSessionKey() {
        val url = jooxSongInfoUrl("abc 1", "hk", wmid = "12345")
        assertTrue(url.startsWith("https://api.joox.com/web-fcgi-bin/web_get_songinfo?"))
        assertTrue(url.contains("wmid=12345"))
        assertTrue(url.contains("songid=abc%201"))
        assertTrue(!url.contains("session_key"))
    }
}
