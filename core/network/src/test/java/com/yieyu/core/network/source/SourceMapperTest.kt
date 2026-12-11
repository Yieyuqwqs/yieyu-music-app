package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.normalizeMusicId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯函数解析的回归测试：字段名、音质词汇、地址归一、占位音频。
 * 这些是「换一版后端就默默错」的地方，所以宁可多写几条。
 */
class SourceMapperTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun obj(text: String) = json.parseToJsonElement(text).jsonObject

    @Test
    fun parseSearch_mapsNeteaseSong() {
        val body = obj(
            """
            {"result":{"songCount":301,"songs":[
              {"id":1431292823,"name":"夜航星 (Night Voyager)","duration":303701,
               "artists":[{"name":"蔡明希（不才）"},{"name":"三体宇宙"}],
               "album":{"name":"我的三体之章北海传 原声音乐集","picUrl":"https://p1.music.126.net/a.jpg"}}
            ]}}
            """.trimIndent(),
        )

        val page = parseSearch(body)

        assertEquals(301, page.total)
        assertEquals(1, page.songs.size)
        val song = page.songs[0]
        assertEquals("1431292823", song.id)
        assertEquals("夜航星 (Night Voyager)", song.name)
        assertEquals("蔡明希（不才）/三体宇宙", song.artist)
        assertEquals("我的三体之章北海传 原声音乐集", song.album)
        assertEquals("https://p1.music.126.net/a.jpg", song.cover)
        assertEquals(303_701L, song.durationMs)
    }

    @Test
    fun parseSearch_toleratesEmptyOrBrokenPayload() {
        assertEquals(0, parseSearch(obj("""{"code":200}""")).songs.size)
        assertEquals(0, parseSearch(obj("""{"result":{}}""")).songs.size)
    }

    @Test
    fun parseCovers_readsAlbumPicUrl() {
        val body = obj(
            """{"songs":[{"id":1,"album":{"picUrl":"https://p/a.jpg"}},{"id":2,"album":{}}]}""",
        )

        val covers = parseCovers(body)

        assertEquals(1, covers.size)
        assertEquals("https://p/a.jpg", covers["1"])
    }

    @Test
    fun parseSuggest_dedupesAndLimitsToEight() {
        val body = obj(
            """
            {"result":{"songs":[{"name":"夜航星"},{"name":"夜航船"}],
                       "artists":[{"name":"夜航星"}],
                       "albums":[{"name":"专辑A"}]}}
            """.trimIndent(),
        )

        val list = parseSuggest(body)

        assertEquals(listOf("夜航星", "夜航船", "专辑A"), list)
    }

    @Test
    fun qualityWords_roundTrip() {
        assertEquals("128k", AudioQuality.STANDARD.qualityWord)
        assertEquals("320k", AudioQuality.HIGH.qualityWord)
        assertEquals("flac", AudioQuality.FLAC.qualityWord)
        assertEquals("flac24bit", AudioQuality.FLAC_24BIT.qualityWord)
        assertEquals("master", AudioQuality.MASTER.qualityWord)

        // 解析服务会把 flac24bit 说成 hires（实测），必须认出来
        assertEquals(AudioQuality.FLAC_24BIT, SourceProtocol.qualityOf("hires", AudioQuality.FLAC))
        assertEquals(AudioQuality.FLAC, SourceProtocol.qualityOf("flac", AudioQuality.HIGH))
        assertEquals(AudioQuality.MASTER, SourceProtocol.qualityOf("master", AudioQuality.FLAC))
        assertEquals(AudioQuality.HIGH, SourceProtocol.qualityOf("unknown", AudioQuality.HIGH))
    }

    @Test
    fun downgradeLadder_endsAt128k() {
        assertTrue(AudioQuality.MASTER.downgradeLadder.last() == "128k")
        assertEquals(listOf("320k", "128k"), AudioQuality.HIGH.downgradeLadder)
    }

    @Test
    fun normalizeBase_acceptsAllTheFormsUserMayPaste() {
        assertEquals("https://c.wwwweb.top", SourceProtocol.normalizeBase("c.wwwweb.top"))
        assertEquals("https://c.wwwweb.top", SourceProtocol.normalizeBase("https://c.wwwweb.top/"))
        assertEquals("http://127.0.0.1:1101", SourceProtocol.normalizeBase("127.0.0.1:1101"))
        assertEquals("http://127.0.0.1:1101", SourceProtocol.normalizeBase("http://127.0.0.1:1101/api/v0/"))
        assertEquals("", SourceProtocol.normalizeBase("   "))
    }

    @Test
    fun errorPlaceholder_isRejected_asBugInOldProject() {
        // 解析服务出错时 data/url 里仍可能是这个「错误提示音」，绝不能当歌播
        assertTrue(SourceProtocol.isErrorPlaceholder("http://127.0.0.1:1101/api/v1/file/er/error.mp3?x=1"))
        assertTrue(SourceProtocol.isErrorPlaceholder(null))
        assertFalse(SourceProtocol.isErrorPlaceholder("http://m8.music.126.net/a.mp3"))
    }

    @Test
    fun platformMapping_coversBothBackends() {
        assertEquals("wyy", SourceProtocol.ikunPlatformOf(com.yieyu.core.domain.repository.MusicPlatform.NETEASE))
        assertEquals("wy", SourceProtocol.lxPlatformOf(com.yieyu.core.domain.repository.MusicPlatform.NETEASE))
        assertEquals("kugou", SourceProtocol.ikunPlatformOf(com.yieyu.core.domain.repository.MusicPlatform.KUGOU))
        assertEquals(null, SourceProtocol.ikunPlatformOf(com.yieyu.core.domain.repository.MusicPlatform.JOOX))
    }

    /**
     * ekey 判定：服务端「没加密」时也会把字段回出来，形态是空串或字符串 "null"。
     * 只判断非 null 会把正常的网易云也当成加密曲 —— 这是以前"放不了歌"的一个来源。
     */
    @Test
    fun hasEkey_treatsBlankAndLiteralNullAsNoEncryption() {
        assertFalse(SourceProtocol.hasEkey(null))
        assertFalse(SourceProtocol.hasEkey(""))
        assertFalse(SourceProtocol.hasEkey("   "))
        assertFalse(SourceProtocol.hasEkey("null"))
        assertFalse(SourceProtocol.hasEkey("NULL"))
        assertTrue(SourceProtocol.hasEkey("8a1b2c3d4e5f=="))
    }

    /** 每个平台认的 id 形态不同：酷狗要小写 hash，QQ 的 songmid 大小写敏感不能动 */
    @Test
    fun normalizeMusicId_matchesWhatEachPlatformExpects() {
        assertEquals("abcdef123456", MusicPlatform.KUGOU.normalizeMusicId("ABCDEF123456"))
        // songmid 大小写敏感：不许被转成小写
        assertEquals("0039MnYb0qxYhV", MusicPlatform.QQ.normalizeMusicId("0039MnYb0qxYhV"))
        assertEquals("1431292823", MusicPlatform.NETEASE.normalizeMusicId("1431292823"))
        assertEquals("1431292823", MusicPlatform.NETEASE.normalizeMusicId(" 1431292823 "))
    }

    /** 能力标记与 2026-12-11 匿名实测对齐：能搜/能解析如实标，未接入不假装 */
    @Test
    fun platformCapability_matchesMeasuredReality() {
        assertTrue(MusicPlatform.NETEASE.searchable)
        assertTrue(MusicPlatform.NETEASE.resolvable)
        assertTrue(MusicPlatform.KUWO.searchable)
        assertTrue(MusicPlatform.KUGOU.searchable)
        // QQ 正式搜索要登录，只有 smartbox 降级搜索
        assertEquals(
            com.yieyu.core.domain.repository.PlatformSearchLevel.DEGRADED,
            MusicPlatform.QQ.searchLevel,
        )
        // 哔哩无网关映射但 dash 音频流匿名直连可播；汽水 search/all 直搜，
        // 版权曲目匿名只有试听、被时长校验拦截不冒充全曲；
        // JOOX 已接入降级搜索+直连（大陆出口 code=-2 地区受限，
        // 需服务区网络+账号）；番茄（无 Web 面、滑块验证）未接入
        assertTrue(MusicPlatform.BILIBILI.searchable)
        assertFalse(MusicPlatform.BILIBILI.resolvable)
        assertTrue(MusicPlatform.BILIBILI.directPlay)
        assertTrue(MusicPlatform.JOOX.searchable)
        assertTrue(MusicPlatform.JOOX.directPlay)
        assertFalse(MusicPlatform.FANQIE.searchable)
        assertTrue(MusicPlatform.QISHUI.searchable)
        assertTrue(MusicPlatform.QISHUI.resolvable)
        assertTrue(MusicPlatform.QISHUI.directPlay)
        // QQ/酷狗网关实测 403，但直连通道已接通，文案如实标直连条件
        assertTrue(MusicPlatform.QQ.resolveBlocked)
        assertTrue(MusicPlatform.KUGOU.resolveBlocked)
        assertTrue(MusicPlatform.QQ.directPlay)
        assertTrue(MusicPlatform.KUGOU.directPlay)
        // 文案与实测逐字对齐：酷狗/哔哩匿名可播、QQ 需登录、
        // 汽水匿名试听被拦截、JOOX 需服务区网络+账号、番茄无 Web 面
        assertEquals("可搜索 · 免费曲目可直连播放（付费需 VIP 登录）", MusicPlatform.KUGOU.capabilityNote)
        assertEquals("降级搜索（信息不全）· 登录后可直连播放", MusicPlatform.QQ.capabilityNote)
        assertEquals("可搜索 · 部分曲目匿名仅试听，登录后直连完整版", MusicPlatform.QISHUI.capabilityNote)
        assertEquals("需服务区网络+账号：可搜索 · 可直连播放（大陆地区受限）", MusicPlatform.JOOX.capabilityNote)
        assertEquals("未接入（无 Web 面，滑块验证无匿名路径）", MusicPlatform.FANQIE.capabilityNote)
        assertEquals(
            "可搜索 · 可播放（视频音频流，支持多P；Hi-Res 需大会员登录）",
            MusicPlatform.BILIBILI.capabilityNote,
        )
    }
}
