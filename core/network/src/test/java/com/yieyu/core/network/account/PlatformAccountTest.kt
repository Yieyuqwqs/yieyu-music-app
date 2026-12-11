package com.yieyu.core.network.account

import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.network.source.parseQqMusicuSearch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformAccountTest {

    @Test
    fun cookieMerge_takesNameValueAndHonorsDeletion() {
        val merged = CookieHeaders.merge(
            "a=1; b=2",
            listOf(
                "b=3; Domain=.example.com; Path=/; HttpOnly",
                "c=4; Path=/",
                "a=; Max-Age=0; Path=/",
            ),
        )
        assertEquals("b=3; c=4", merged)
    }

    @Test
    fun hasLoginCookie_perPlatformKeyNames() {
        assertTrue(
            PlatformAccountStore.hasLoginCookie(MusicPlatform.NETEASE, "MUSIC_U=abc; os=pc"),
        )
        assertFalse(
            PlatformAccountStore.hasLoginCookie(MusicPlatform.NETEASE, "os=pc"),
        )
        assertTrue(
            PlatformAccountStore.hasLoginCookie(MusicPlatform.QQ, "uin=o123; qm_keyst=xyz"),
        )
        assertFalse(
            PlatformAccountStore.hasLoginCookie(MusicPlatform.BILIBILI, "buvid3=abc"),
        )
        assertFalse(
            PlatformAccountStore.hasLoginCookie(MusicPlatform.FANQIE, "sessionid=abc"),
        )
        // 汽水确认后可能是 sessionid_ss 一组，只认 sessionid 会误判未登录
        assertTrue(
            PlatformAccountStore.hasLoginCookie(
                MusicPlatform.QISHUI, "sessionid_ss=abc; sid_tt=def",
            ),
        )
        assertFalse(
            PlatformAccountStore.hasLoginCookie(
                MusicPlatform.QISHUI, "passport_csrf_token=abc",
            ),
        )
    }

    @Test
    fun qishuiQrState_measuredShapes() {
        // 2026-12-11 实测：出码后轮询回 error_code=0 / status=new
        assertEquals(QishuiQrState.WAITING, qishuiQrState(0, "new", false))
        assertEquals(QishuiQrState.SCANNED, qishuiQrState(0, "scanned", false))
        assertEquals(QishuiQrState.CONFIRMED, qishuiQrState(0, "confirmed", false))
        assertEquals(QishuiQrState.CONFIRMED, qishuiQrState(0, null, true))
        // error_code=2 是过期，status="2" 却是已扫码，别混
        assertEquals(QishuiQrState.EXPIRED, qishuiQrState(2, null, false))
        assertEquals(QishuiQrState.SCANNED, qishuiQrState(0, "2", false))
        assertEquals(QishuiQrState.EXPIRED, qishuiQrState(0, "expired", false))
        // 7 是临时限流继续等；2046 二次验证不绕过；4031 如实失败
        assertEquals(QishuiQrState.RATE_LIMITED, qishuiQrState(7, null, false))
        assertEquals(QishuiQrState.SECOND_VERIFY, qishuiQrState(2046, "scanned", false))
        assertEquals(QishuiQrState.FAILED, qishuiQrState(4031, null, false))
    }

    @Test
    fun cookieHostSuffixes_neverIncludeResolveGatewayOrCdn() {
        val all = PlatformAccountStore.COOKIE_HOST_SUFFIXES.values.flatten()
        assertTrue(all.none { it.contains("wwwweb") || it.contains("gtimg") })
        assertEquals(
            listOf("y.qq.com"),
            PlatformAccountStore.COOKIE_HOST_SUFFIXES[MusicPlatform.QQ],
        )
    }

    @Test
    fun hash33_matchesPtloginAlgorithm() {
        // 手算：空串 0；"a" = 97；"ab" = 97*33+98 = 3299
        assertEquals(0, hash33(""))
        assertEquals(97, hash33("a"))
        assertEquals(3299, hash33("ab"))
        assertTrue(hash33("some-qrsig-value") >= 0)
    }

    @Test
    fun parsePtuiCallback_extractsCodeUrlNickname() {
        val parsed = parsePtuiCallback(
            "ptuiCB('0','0','https://ssl.ptlogin2.graph.qq.com/check_sig?x=1'," +
                "'0','登录成功！','小明')",
        )
        assertEquals("0", parsed?.code)
        assertEquals("https://ssl.ptlogin2.graph.qq.com/check_sig?x=1", parsed?.url)
        assertEquals("小明", parsed?.nickname)
        assertEquals("66", parsePtuiCallback("ptuiCB('66','0','','0','二维码未失效。','')")?.code)
        assertNull(parsePtuiCallback("not a callback"))
    }

    @Test
    fun parseQqMusicuSearch_fullFields() {
        val root = Json.parseToJsonElement(
            """
            {"code":0,"req_0":{"code":0,"data":{
              "meta":{"sum":42},
              "body":{"song":{"list":[
                {"mid":"003abc","name":"晴天","interval":269,
                 "singer":[{"name":"周杰伦","mid":"0025NhlN2yWrP4"}],
                 "album":{"name":"叶惠美","mid":"000MkMni19ClKG"}}
              ]}}
            }}}
            """.trimIndent(),
        ).jsonObject
        val page = parseQqMusicuSearch(root)
        assertEquals(42, page?.total)
        val song = page?.songs?.single()
        assertEquals("003abc", song?.id)
        assertEquals("叶惠美", song?.album)
        assertEquals("000MkMni19ClKG", song?.albumId)
        assertEquals(269_000L, song?.durationMs)
        assertTrue(song?.cover?.contains("000MkMni19ClKG") == true)
    }

    @Test
    fun parseQqMusicuSearch_rejectedReturnsNull() {
        val root = Json.parseToJsonElement(
            """{"code":0,"req_0":{"code":2001,"data":{}}}""",
        ).jsonObject
        assertNull(parseQqMusicuSearch(root))
    }

    @Test
    fun parseNeteaseMyPlaylists_mapsFields() {
        val root = Json.parseToJsonElement(
            """
            {"code":200,"playlist":[
              {"id":123,"name":"我喜欢的音乐","coverImgUrl":"http://p1.music.126.net/x.jpg",
               "trackCount":88,"playCount":1000,"creator":{"nickname":"yie"}}
            ]}
            """.trimIndent(),
        ).jsonObject
        val playlists = parseNeteaseMyPlaylists(root)
        assertEquals(1, playlists.size)
        assertEquals("123", playlists[0].id)
        assertEquals(88, playlists[0].trackCount)
        assertTrue(playlists[0].coverUrl?.startsWith("https://") == true)
    }
}
