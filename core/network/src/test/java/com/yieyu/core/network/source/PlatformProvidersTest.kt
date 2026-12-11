package com.yieyu.core.network.source

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 各平台解析纯函数：样本来自 2026-12-11 匿名实测（已截断/脱敏，只留字段形态）。
 * 接口形态一变，这些测试先红，比用户搜不到再查便宜。
 */
class PlatformProvidersTest {

    private val json = Json { ignoreUnknownKeys = true }
    private fun obj(text: String) = json.parseToJsonElement(text).jsonObject

    // ------------------------------------------------------------ 酷我

    @Test
    fun kuwo_parsesPseudoJsonAndStripsMusicPrefix() {
        val text = "{'TOTAL':'3598','abslist':[" +
            "{'AARTIST':'','ALBUM':'叶惠美','ALBUMID':'0','ARTIST':'周杰伦','ARTISTID':'336','DURATION':'269'," +
            "'MUSICRID':'MUSIC_51685512','NAME':'晴天&nbsp;(KTV版伴奏)'," +
            "'SONGNAME':'晴天&nbsp;(KTV版伴奏)','web_albumpic_short':''," +
            "'web_artistpic_short':'120/s4s56/58/291211030.jpg'}," +
            "{'AARTIST':'','ALBUM':'','ARTIST':'歌手乙','DURATION':'200'," +
            "'MUSICRID':'MUSIC_123','SONGNAME':'第二首','web_artistpic_short':''}]}"
        val page = parseKuwoSearch(text)
        assertEquals(3598, page.total)
        assertEquals(2, page.songs.size)
        assertEquals("51685512", page.songs[0].id)
        assertEquals("晴天 (KTV版伴奏)", page.songs[0].name)
        assertEquals(listOf("周杰伦"), page.songs[0].artists)
        assertEquals("叶惠美", page.songs[0].album)
        // ALBUMID 实测常为 0 = 没有，如实留空；ARTISTID 有值要带上
        assertNull(page.songs[0].albumId)
        assertEquals("336", page.songs[0].artistId)
        assertEquals(269_000L, page.songs[0].durationMs)
        // 专辑图为空时退歌手图
        assertEquals(
            "https://img1.kuwo.cn/star/starheads/120/s4s56/58/291211030.jpg",
            page.songs[0].cover,
        )
        // 字段不串到下一首
        assertEquals("歌手乙", page.songs[1].artists[0])
        assertNull(page.songs[1].cover)
    }

    @Test
    fun kuwo_lyricListBecomesLrc() {
        val root = obj(
            """{"data":{"lrclist":[{"lineLyric":"故事的小黄花","time":"29.26"},""" +
                """{"lineLyric":"从出生那年就飘着","time":"32.66"}]}}""",
        )
        assertEquals("[00:29.26]故事的小黄花\n[00:32.66]从出生那年就飘着", parseKuwoLyric(root))
    }

    // ------------------------------------------------------------ 酷狗

    @Test
    fun kugou_parsesHashCoverAndDuration() {
        val root = obj(
            """{"status":1,"data":{"total":480,"info":[{"hash":"B3A52A7A958BF0AED0EBFBA2E9A818B7",""" +
                """"songname":"晴天","singername":"周杰伦","album_name":"叶惠美","album_id":"958909","duration":269,""" +
                """"trans_param":{"union_cover":"http://imge.kugou.com/stdmusic/{size}/20230920/x.jpg"}}]}}""",
        )
        val page = parseKugouSearch(root)
        assertEquals(480, page.total)
        assertEquals("b3a52a7a958bf0aed0ebfba2e9a818b7", page.songs[0].id)
        assertEquals("https://imge.kugou.com/stdmusic/480/20230920/x.jpg", page.songs[0].cover)
        assertEquals(269_000L, page.songs[0].durationMs)
        assertEquals("958909", page.songs[0].albumId)
        // 酷狗搜索不给 singer id，歌手入口靠名字降级
        assertNull(page.songs[0].artistId)
    }

    @Test
    fun kugou_suggestAndLyricCandidateAndContent() {
        val suggest = obj(
            """{"status":1,"data":[{"RecordDatas":[{"HintInfo":"晴天"},{"HintInfo":"晴天娃娃"}]}]}""",
        )
        assertEquals(listOf("晴天", "晴天娃娃"), parseKugouSuggest(suggest))

        val candidate = obj(
            """{"candidates":[{"id":"274944371","accesskey":"2A7B35884B3C20E9D3281686BA59A3F8"}]}""",
        )
        assertEquals(
            "274944371" to "2A7B35884B3C20E9D3281686BA59A3F8",
            parseKugouLyricCandidate(candidate),
        )

        val content = obj("""{"content":"WzAwOjAxLjAwXeaVheS6iw=="}""")
        assertEquals("[00:01.00]故事", parseKugouLyricContent(content))
    }

    // ------------------------------------------------------------ QQ

    @Test
    fun qq_smartboxSongsKeepSongmidCaseAndLeaveMissingFieldsEmpty() {
        val root = obj(
            """{"code":0,"data":{"singer":{"count":1,"itemlist":[{"mid":"0025NhlN2yWrP4","name":"周杰伦"}]},"song":{"count":2,"itemlist":[""" +
                """{"docid":"97773","id":"97773","mid":"0039MnYb0qxYhV","name":"晴天","singer":"周杰伦"},""" +
                """{"docid":"1","id":"1","name":"没有mid的条目","singer":"某人"}]}}}""",
        )
        val songs = parseQqSmartboxSongs(root)
        assertEquals(1, songs.size)
        assertEquals("0039MnYb0qxYhV", songs[0].id)
        assertNull(songs[0].album)
        assertNull(songs[0].albumId)
        // singer 分区名字完全一致时带上歌手 mid
        assertEquals("0025NhlN2yWrP4", songs[0].artistId)
        assertNull(songs[0].cover)
        assertEquals(0L, songs[0].durationMs)
    }

    @Test
    fun qq_lyricRejectsErrorCode() {
        assertNull(parseQqLyric(obj("""{"retcode":-1310,"code":-1310}""")))
        val lyric = parseQqLyric(obj("""{"code":0,"lyric":"[00:01.00]词","trans":""}"""))
        assertEquals("[00:01.00]词", lyric?.lrc)
    }

    // ------------------------------------------------------------ 哔哩

    @Test
    fun bilibili_parsesVideoResultAndStripsHighlight() {
        val root = obj(
            """{"code":0,"data":{"numResults":1000,"result":[{"type":"video",""" +
                """"bvid":"BV1BZbSzZEGT","title":"《<em class=\"keyword\">晴天</em>》- 周杰伦",""" +
                """"author":"VV音乐局","mid":1346923466,"duration":"4:30",""" +
                """"pic":"//i0.hdslb.com/bfs/archive/x.jpg"}]}}""",
        )
        val page = parseBilibiliSearch(root)
        assertEquals(1000, page.total)
        assertEquals("BV1BZbSzZEGT", page.songs[0].id)
        assertEquals("《晴天》- 周杰伦", page.songs[0].name)
        assertEquals("https://i0.hdslb.com/bfs/archive/x.jpg", page.songs[0].cover)
        assertEquals(270_000L, page.songs[0].durationMs)
        assertEquals("1346923466", page.songs[0].artistId)
        assertNull(page.songs[0].albumId)
        assertEquals(3_723_000L, parseBilibiliDurationMs("1:02:03"))
        assertEquals(0L, parseBilibiliDurationMs("abc"))
    }

    // ------------------------------------------------------------ 汽水

    @Test
    fun qishui_playlistIdsTitlesAndDetailTracks() {
        val search = obj(
            """{"result_groups":[{"id":"playlists","data":[{"meta":{"item_type":"playlist"},"""
                + """"entity":{"playlist":{"id":"7638128119917232168","title":"晴天"}}}]}]}""",
        )
        assertEquals(listOf("7638128119917232168"), parseQishuiPlaylistIds(search))
        assertEquals(listOf("晴天"), parseQishuiPlaylistTitles(search))

        val detail = obj(
            """{"media_resources":[{"id":"7459967836317698085","type":"track","entity":{"track_wrapper":{"track":{"id":"7459967836317698085","name":"晴天","duration":239832,"artists":[{"id":"1","name":"某歌手"}],"album":{"id":"2","name":"晴天","url_cover":{"uri":"tos-cn-v-2774c002/abc","urls":["https://p3-luna.douyinpic.com/img/"],"template_prefix":"tplv-b829550vbb"}}}}}}]}""",
        )
        val songs = parseQishuiPlaylistDetail(detail)
        assertEquals(1, songs.size)
        assertEquals("7459967836317698085", songs[0].id)
        assertEquals("2", songs[0].albumId)
        assertEquals("1", songs[0].artistId)
        assertEquals(239_832L, songs[0].durationMs)
        assertEquals(
            "https://p3-luna.douyinpic.com/img/tos-cn-v-2774c002/abc" +
                "~tplv-b829550vbb-crop-center:400:400.jpg",
            songs[0].cover,
        )
    }

    @Test
    fun bilibili_suggestValues() {
        val root = obj(
            """{"code":0,"result":{"tag":[{"value":"晴天 周杰伦"},{"value":"晴天"}]}}""",
        )
        assertEquals(listOf("晴天 周杰伦", "晴天"), parseBilibiliSuggest(root))
        assertTrue(parseBilibiliSuggest(obj("""{"code":0}""")).isEmpty())
    }
}
