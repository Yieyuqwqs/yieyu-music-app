package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.network.account.parseBilibiliFavFolders
import com.yieyu.core.network.account.parseKugouMyPlaylists
import com.yieyu.core.network.account.parseKuwoMyPlaylists
import com.yieyu.core.network.account.parseQqMyPlaylists
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 平台直连与个人歌单解析纯函数：样本形态来自 2026-12-11 实测（匿名能测的为实测形态；需登录的按公开协议，
 * 待真机验证）。 */
class DirectPlayTest {

    private val json = Json { ignoreUnknownKeys = true }
    private fun obj(text: String) = json.parseToJsonElement(text).jsonObject

    // ------------------------------------------------------------ QQ vkey

    @Test
    fun qqVkey_anonRejected_noUrl() {
        // 匿名实测：retcode=104009、purl 为空
        val root = obj(
            """{"code":0,"req_0":{"code":0,"data":{"retcode":104009,""" +
                """"sip":["http://aqqmusic.tc.qq.com/"],""" +
                """"midurlinfo":[{"songmid":"0039MnYb0qxYhV","purl":"","result":0}]}}}""",
        )
        val result = parseQqVkey(root, qqTiers(AudioQuality.MASTER))
        assertNull(result.best)
        assertEquals(104009, result.retcode)
    }

    @Test
    fun qqVkey_withPurl_joinsSip() {
        val root = obj(
            """{"code":0,"req_0":{"code":0,"data":{"retcode":0,""" +
                """"sip":["https://aqqmusic.tc.qq.com/"],""" +
                """"midurlinfo":[{"purl":"M8000039MnYb0qxYhV.mp3?vkey=ABC&uin=1"}]}}}""",
        )
        val batch = parseQqVkey(root, qqTiers(AudioQuality.HIGH))
        assertEquals(
            "https://aqqmusic.tc.qq.com/M8000039MnYb0qxYhV.mp3?vkey=ABC&uin=1",
            batch.best?.url,
        )
        assertEquals(AudioQuality.HIGH, batch.best?.tier?.quality)
    }

    @Test
    fun qqTiers_ladderDownFromRequested() {
        assertEquals(
            listOf("F000", "M800", "M500"),
            qqTiers(AudioQuality.MASTER).map { it.prefix },
        )
        assertEquals(listOf("M800", "M500"), qqTiers(AudioQuality.HIGH).map { it.prefix })
        assertEquals(listOf("M500"), qqTiers(AudioQuality.STANDARD).map { it.prefix })
    }

    @Test
    fun qqVkey_threeTiersOneResponse_picksHighestAvailable() {
        // 一次请求三档：FLAC 无权益 purl 空、320/128 有链，取 320
        val root = obj(
            """{"code":0,"req_0":{"code":0,"data":{"retcode":0,""" +
                """"sip":["https://aqqmusic.tc.qq.com/"],""" +
                """"midurlinfo":[""" +
                """{"songmid":"0039MnYb0qxYhV","filename":"F0000039MnYb0qxYhV.flac","purl":""},""" +
                """{"songmid":"0039MnYb0qxYhV","filename":"M8000039MnYb0qxYhV.mp3","purl":"M8000039MnYb0qxYhV.mp3?vkey=A"},""" +
                """{"songmid":"0039MnYb0qxYhV","filename":"M5000039MnYb0qxYhV.mp3","purl":"M5000039MnYb0qxYhV.mp3?vkey=B"}]}}}""",
        )
        val batch = parseQqVkey(root, qqTiers(AudioQuality.MASTER))
        assertEquals(3, batch.entries.size)
        assertNull(batch.entries[0].url)
        assertEquals(AudioQuality.HIGH, batch.best?.tier?.quality)
        assertEquals(
            "https://aqqmusic.tc.qq.com/M8000039MnYb0qxYhV.mp3?vkey=A",
            batch.best?.url,
        )
    }

    @Test
    fun qqVkey_reorderedEntries_matchedByFilenameNotIndex() {
        // 服务端重排条目时按 filename 前缀对档，不把 128 链报成 FLAC
        val root = obj(
            """{"code":0,"req_0":{"code":0,"data":{"retcode":0,""" +
                """"sip":["https://aqqmusic.tc.qq.com/"],""" +
                """"midurlinfo":[""" +
                """{"filename":"M5000039MnYb0qxYhV.mp3","purl":"M5000039MnYb0qxYhV.mp3?vkey=B"},""" +
                """{"filename":"F0000039MnYb0qxYhV.flac","purl":"F0000039MnYb0qxYhV.flac?vkey=C"}]}}}""",
        )
        val batch = parseQqVkey(root, qqTiers(AudioQuality.MASTER))
        assertEquals(AudioQuality.FLAC, batch.best?.tier?.quality)
        assertEquals(
            "https://aqqmusic.tc.qq.com/F0000039MnYb0qxYhV.flac?vkey=C",
            batch.best?.url,
        )
        assertNull(batch.entries[1].url)
    }

    @Test
    fun qqVkeyRequestBody_allTiersOneRequestAndGuid() {
        val body = qqVkeyRequestBody(
            mid = "0039MnYb0qxYhV",
            uin = "12345",
            musickey = "test-key",
            tiers = qqTiers(AudioQuality.MASTER),
            guid = "9876543210",
        )
        val param = ((obj(body)["req_0"] as kotlinx.serialization.json.JsonObject)
            ["param"] as kotlinx.serialization.json.JsonObject)
        assertEquals("9876543210", param.str("guid"))
        val filenames = (param["filename"] as kotlinx.serialization.json.JsonArray)
            .map { (it as kotlinx.serialization.json.JsonPrimitive).content }
        assertEquals(
            listOf(
                "F0000039MnYb0qxYhV.flac",
                "M8000039MnYb0qxYhV.mp3",
                "M5000039MnYb0qxYhV.mp3",
            ),
            filenames,
        )
        // songmid/songtype 与 filename 逐项对应（同歌重复）
        val mids = (param["songmid"] as kotlinx.serialization.json.JsonArray)
            .map { (it as kotlinx.serialization.json.JsonPrimitive).content }
        assertEquals(List(3) { "0039MnYb0qxYhV" }, mids)
        val types = (param["songtype"] as kotlinx.serialization.json.JsonArray).size
        assertEquals(3, types)
    }

    @Test
    fun qqGuid_randomTenDigitsNotHardcoded() {
        val a = qqGuid(kotlin.random.Random(42))
        val b = qqGuid(kotlin.random.Random(7))
        for (guid in listOf(a, b)) {
            assertEquals(10, guid.length)
            assertTrue(guid.all { it.isDigit() })
            assertTrue(guid.first() != '0')
        }
        assertTrue(a != b)
        // 默认随机源同样是 10 位数字串（不再写死 1234567890）
        assertTrue(
            qqGuid().let { guid ->
                guid.length == 10 && guid.first() in '1'..'9' &&
                    guid.all { it in '0'..'9' }
            },
        )
    }

    // ------------------------------------------------------------ 酷狗直连

    @Test
    fun kugouPlayInfo_freeSong_urlAndQuality() {
        // 真实响应 backup_url 是数组（2026-12-13 实测），不是字符串
        val root = obj(
            """{"status":1,"errcode":0,"bitRate":128,""" +
                """"url":"http://fs.w.kugou.com/abc/song.mp3","backup_url":["http://x/y.mp3"]}""",
        )
        val resolved = parseKugouPlayInfo(root)
        assertEquals("https://fs.w.kugou.com/abc/song.mp3", resolved?.url)
        assertEquals(AudioQuality.STANDARD, resolved?.quality)
        // backup_url 同流备用链进 backupUrl（升级 https）；升级前明文原链进
        // fallbackUrl（受明文开关管），两字段不互相充数
        assertEquals("https://x/y.mp3", resolved?.backupUrl)
        assertEquals("http://fs.w.kugou.com/abc/song.mp3", resolved?.fallbackUrl)
    }

    @Test
    fun kugouPlayInfo_paidSong_null() {
        // 付费曲目实测：status=0、error=需要付费、url 为空
        val root = obj("""{"status":0,"errcode":0,"error":"需要付费","url":"","privilege":10}""")
        assertNull(parseKugouPlayInfo(root))
    }

    // ------------------------------------------------------------ 哔哩直连

    @Test
    fun bilibiliDash_picksHighestForHighAndReferer() {
        val root = obj(
            """{"code":0,"data":{"dash":{"audio":[""" +
                """{"id":30232,"bandwidth":82687,"codecs":"mp4a.40.2","baseUrl":"https://cdn.example/a.m4s?deadline=1797000000"},""" +
                """{"id":30280,"bandwidth":184052,"codecs":"mp4a.40.2","baseUrl":"https://cdn.example/b.m4s?deadline=1797000000",""" +
                """"backupUrl":["https://cdn2.example/b.m4s?deadline=1797000000","https://cdn.example/b.m4s?deadline=1797000000","notaurl"]},""" +
                """{"id":30216,"bandwidth":65698,"codecs":"mp4a.40.2","baseUrl":"https://cdn.example/c.m4s"}]}}}""",
        )
        val high = parseBilibiliDashAudio(root, AudioQuality.HIGH)
        assertEquals("https://cdn.example/b.m4s?deadline=1797000000", high?.url)
        assertEquals(AudioQuality.HIGH, high?.quality)
        // CDN 认桌面 UA + Referer，两样都带；backupUrl 首条作 backupUrl
        // （与主链相同/非法条目已过滤）
        assertEquals(BILIBILI_DESKTOP_HEADERS, high?.headers)
        assertTrue(high?.headers?.get("User-Agent")?.contains("Chrome") == true)
        assertEquals("https://www.bilibili.com/", high?.headers?.get("Referer"))
        assertEquals("https://cdn2.example/b.m4s?deadline=1797000000", high?.backupUrl)
        assertEquals(1797000000000L, high?.expiresAtMs)
        val standard = parseBilibiliDashAudio(root, AudioQuality.STANDARD)
        assertEquals("https://cdn.example/a.m4s?deadline=1797000000", standard?.url)
        assertEquals(AudioQuality.STANDARD, standard?.quality)
    }

    @Test
    fun bilibiliCid_firstPage() {
        assertEquals(123L, parseBilibiliCid(obj("""{"code":0,"data":[{"cid":123,"page":1}]}""")))
        assertNull(parseBilibiliCid(obj("""{"code":-404,"data":null}""")))
    }

    // ------------------------------------------------------------ 汽水直连

    private fun qishuiRoot(trackMs: Long, videoSec: Double): String {
        val model = """{"status":10,"video_duration":$videoSec,"video_list":[""" +
            """{"main_url":"https://cdn.example/high.m4a","backup_url":"https://cdn2.example/high.m4a",""" +
            """"video_meta":{"quality":"highest","bitrate":257707}},""" +
            """{"main_url":"https://cdn.example/mid.m4a","video_meta":{"quality":"higher","bitrate":129648}}]}"""
        val escaped = model.replace("\\", "\\\\").replace("\"", "\\\"")
        return """{"track":{"id":"1","duration":$trackMs},""" +
            """"track_player":{"expire_at":1797000000,"video_model":"$escaped"}}"""
    }

    @Test
    fun qishui_fullTrack_picksHighestGear() {
        val result = parseQishuiTrackPlayer(
            obj(qishuiRoot(172920, 172.921)), AudioQuality.HIGH, json,
        )
        assertTrue(result is QishuiPlayResult.Full)
        val resolved = (result as QishuiPlayResult.Full).resolved
        assertEquals("https://cdn.example/high.m4a", resolved.url)
        assertEquals(AudioQuality.HIGH, resolved.quality)
        // gear 自带 backup_url 进 backupUrl，主链失败自动切备用 CDN
        assertEquals("https://cdn2.example/high.m4a", resolved.backupUrl)
    }

    @Test
    fun qishui_previewOnly_notFakedAsFull() {
        // 版权曲目匿名实测：186 秒的歌只有 60 秒试听
        val result = parseQishuiTrackPlayer(
            obj(qishuiRoot(186307, 60.001)), AudioQuality.HIGH, json,
        )
        assertTrue(result is QishuiPlayResult.PreviewOnly)
        assertEquals(60L, (result as QishuiPlayResult.PreviewOnly).previewSeconds)
    }

    @Test
    fun qishuiSearchAll_tracksGroupOnly() {
        val root = obj(
            """{"result_groups":[""" +
                """{"id":"tracks","data":[{"entity":{"track":{"id":"771","name":"晴天",""" +
                """"artists":[{"id":"9","name":"歌手"}],"album":{"id":"8","name":"专辑"},""" +
                """"duration":172920}}}]},""" +
                """{"id":"playlists","data":[{"entity":{"playlist":{"id":"5","title":"歌单"}}}]}]}""",
        )
        val songs = parseQishuiSearchAllTracks(root)
        assertEquals(1, songs.size)
        assertEquals("771", songs[0].id)
        assertEquals("歌手", songs[0].artist)
        assertEquals(172920L, songs[0].durationMs)
    }

    // ------------------------------------------------------------ 歌单导入

    @Test
    fun kugouSpecialPage_filenameSplit() {
        val root = obj(
            """{"status":1,"data":{"total":194,"info":[""" +
                """{"hash":"A6049AAB184A305CAA906C6BBB8E8233","filename":"周杰伦 - 晴天",""" +
                """"album_id":978031,"album_audio_id":123,"duration":269}]}}""",
        )
        val (total, songs) = parseKugouSpecialPage(root)!!
        assertEquals(194, total)
        assertEquals("a6049aab184a305caa906c6bbb8e8233", songs[0].id)
        assertEquals("晴天", songs[0].title)
        assertEquals("周杰伦", songs[0].artist)
    }

    @Test
    fun kuwoPlaylistPage_okAndMissing() {
        val root = obj(
            """{"result":"ok","title":"歌单名","total":177,"pic":"http://img.example/p.jpg",""" +
                """"musiclist":[{"id":"226543302","name":"最伟大的作品","artist":"周杰伦",""" +
                """"album":"最伟大的作品","duration":"244","albumpic":"http://img.example/a.jpg"}]}""",
        )
        val page = parseKuwoPlaylistPage(root)!!
        assertEquals("歌单名", page.name)
        assertEquals(177, page.declaredTrackCount)
        assertEquals("226543302", page.songs[0].id)
        assertEquals(244000L, page.songs[0].durationMs)
        assertNull(parseKuwoPlaylistPage(obj("""{"result":"ok","total":0,"musiclist":[]}""")))
    }

    @Test
    fun bilibiliFavPage_skipsInvalidVideos() {
        val root = obj(
            """{"code":0,"data":{"info":{"title":"默认收藏夹","media_count":2},""" +
                """"medias":[""" +
                """{"id":111,"bvid":"BV1xx","title":"晴天","duration":269,"attr":0,""" +
                """"cover":"http://i.example/c.jpg","upper":{"mid":7,"name":"UP主"}},""" +
                """{"id":112,"bvid":"BV1yy","title":"已失效视频","duration":0,"attr":1}]}}""",
        )
        val page = parseBilibiliFavPage(root)
        assertEquals(2, page.rawCount)
        assertEquals(1, page.songs.size)
        assertEquals("BV1xx", page.songs[0].id)
        assertEquals("111", page.songs[0].platformAltId)
    }

    // ------------------------------------------------------------ 个人歌单

    @Test
    fun qqMyPlaylists_dissidOnly() {
        val root = obj(
            """{"code":0,"data":{"disslist":[""" +
                """{"dissid":"12345","dissname":"我喜欢","songnum":42,"picurl":"http://y.example/p.jpg"},""" +
                """{"dissid":"0","dissname":"坏条目","songnum":1}]}}""",
        )
        val playlists = parseQqMyPlaylists(root)
        assertEquals(1, playlists.size)
        assertEquals("我喜欢", playlists[0].name)
        assertEquals(42, playlists[0].trackCount)
        assertTrue(parseQqMyPlaylists(obj("""{"code":2000}""")).isEmpty())
    }

    @Test
    fun kugouMyPlaylists_statusGate() {
        assertNull(parseKugouMyPlaylists(obj("""{"status":0,"error_code":20010}""")))
        val root = obj(
            """{"status":1,"data":{"info":[{"listid":999,"name":"我喜欢","count":10,""" +
                """"pic":"http://imge.example/{size}/p.jpg"}]}}""",
        )
        val playlists = parseKugouMyPlaylists(root)!!
        assertEquals("999", playlists[0].id)
        assertEquals("https://imge.example/240/p.jpg", playlists[0].coverUrl)
    }

    @Test
    fun kuwoMyPlaylists_successGate() {
        assertNull(
            parseKuwoMyPlaylists(obj("""{"success":false,"message":"The request is illegal!"}""")),
        )
        val root = obj(
            """{"success":true,"data":[{"id":555,"name":"我喜欢的音乐","musicNum":3}]}""",
        )
        assertEquals("555", parseKuwoMyPlaylists(root)!![0].id)
    }

    @Test
    fun bilibiliFavFolders_parse() {
        val root = obj(
            """{"code":0,"data":{"list":[{"id":777,"title":"默认收藏夹","media_count":9,""" +
                """"cover":"http://i.example/c.jpg","intro":""}]}}""",
        )
        val playlists = parseBilibiliFavFolders(root)
        assertEquals("777", playlists[0].id)
        assertEquals(9, playlists[0].trackCount)
    }

    /** 分P缓存：命中省一步 pagelist，过期/空列表不命中（下架不被缓存放大） */
    @Test
    fun bilibiliPagelistCache_hitExpiryAndEmpty() {
        BilibiliPagelistCache.clearForTest()
        val pages = listOf(BilibiliPage(page = 1, cid = 42L, part = "P1", durationMs = 1000L))
        BilibiliPagelistCache.put("BV1test", pages, nowMs = 1_000L)
        assertEquals(pages, BilibiliPagelistCache.get("BV1test", nowMs = 2_000L))
        // 30 分钟后过期
        assertNull(BilibiliPagelistCache.get("BV1test", nowMs = 1_000L + 31 * 60 * 1000L))
        // 空列表不进缓存
        BilibiliPagelistCache.put("BV1empty", emptyList(), nowMs = 1_000L)
        assertNull(BilibiliPagelistCache.get("BV1empty", nowMs = 2_000L))
        BilibiliPagelistCache.clearForTest()
    }
}
