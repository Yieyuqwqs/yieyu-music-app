package com.yieyu.core.network.source

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MvRepositoryTest {

    private fun root(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun neteaseMvIdAndUrl() {
        assertEquals(
            420144L,
            parseNeteaseMvId(root("""{"songs":[{"name":"演员","mvid":420144}]}""")),
        )
        assertNull(parseNeteaseMvId(root("""{"songs":[{"name":"无MV","mvid":0}]}""")))
        assertEquals(
            "https://vod-a.test/mv.mp4",
            parseNeteaseMvUrl(
                root("""{"code":200,"data":{"url":"https://vod-a.test/mv.mp4","r":720}}"""),
            ),
        )
        assertNull(parseNeteaseMvUrl(root("""{"code":-462,"data":null}""")))
    }

    @Test
    fun kugouOfficialOnlyStrictMatch() {
        val song = Song(
            id = "h", title = "演员", artist = "薛之谦", source = MusicPlatform.KUGOU,
        )
        val search = root(
            """{"data":{"lists":[
              {"MvName":"演员","SingerName":"薛之谦","MvHash":"SHORT","IsOfficial":0},
              {"MvName":"演员","SingerName":"薛之谦","MvHash":"OFFICIAL","IsOfficial":1}
            ]}}""",
        )
        assertEquals("OFFICIAL", parseKugouOfficialMvHash(search, song))
        val live = root(
            """{"data":{"lists":[
              {"MvName":"演员 (Live)","SingerName":"薛之谦","MvHash":"LIVE","IsOfficial":1}
            ]}}""",
        )
        assertNull(parseKugouOfficialMvHash(live, song))
    }

    @Test
    fun kugouOptionsDescending() {
        val options = parseKugouMvOptions(
            root(
                """{"mvdata":{
                  "sd":{"downurl":"https://cdn-a.test/sd.mp4"},
                  "rq":{"downurl":"https://cdn-a.test/rq.mp4"}
                }}""",
            ),
        )
        assertEquals(listOf("1080p", "360p"), options.map { it.label })
    }

    @Test
    fun bilibiliDashVideoAndAudio() {
        val stream = parseBilibiliMvStream(
            root(
                """{"data":{"dash":{
                  "video":[
                    {"id":80,"height":1080,"bandwidth":3000000,"baseUrl":"https://cdn-a.test/v1080.m4s"},
                    {"id":64,"height":720,"bandwidth":1500000,"baseUrl":"https://cdn-a.test/v720.m4s"}
                  ],
                  "audio":[
                    {"id":30280,"bandwidth":192000,"codecs":"mp4a","baseUrl":"https://cdn-a.test/a.m4s"}
                  ]
                }}}""",
            ),
            "演员",
        )
        assertEquals(listOf("1080p", "720p"), stream?.options?.map { it.label })
        assertEquals("https://cdn-a.test/a.m4s", stream?.audioUrl)
    }

    @Test
    fun qqDetailAndSmartboxVidStrict() {
        val song = Song(
            id = "song-a", title = "演员", artist = "薛之谦",
            source = MusicPlatform.QQ,
        )
        assertEquals(
            "mv-a",
            parseQqDetailMvVid(
                root("""{"data":[{"name":"演员","mv":{"vid":"mv-a"}}]}"""),
            ),
        )
        assertNull(
            parseQqDetailMvVid(root("""{"data":[{"name":"演员","mv":{"vid":""}}]}""")),
        )
        // smartbox 实测形态：MV 组 name/singer/vid，严配歌名歌手，合唱版不冒充
        val smartbox = root(
            """{"data":{"mv":{"itemlist":[
              {"name":"演员","singer":"薛之谦/王二妮","vid":"mv-b"},
              {"name":"演员","singer":"薛之谦","vid":"mv-a"}
            ]}}}""",
        )
        assertEquals("mv-a", parseQqSmartboxMvVid(smartbox, song))
    }

    @Test
    fun qqMvUrlsOptions() {
        val root = root(
            """{"req_0":{"data":{"mv-a":{"mp4":[
              {"filetype":10,"freeflow_url":["https://cdn-a.test/sd.mp4"]},
              {"filetype":40,"freeflow_url":[],"url":["https://cdn-a.test/hd.mp4"]},
              {"filetype":70,"freeflow_url":[],"url":[]}
            ]}}}}""",
        )
        val options = parseQqMvOptions(root, "mv-a")
        assertEquals(
            listOf("https://cdn-a.test/hd.mp4", "https://cdn-a.test/sd.mp4"),
            options.map { it.url },
        )
    }

    @Test
    fun kuwoVideoSearchStrictAndPlayUrl() {
        val song = Song(
            id = "123", title = "演员", artist = "薛之谦",
            source = MusicPlatform.KUWO, durationMs = 261_000,
        )
        // ft=video 实测伪 JSON 形态：Live 版歌名带后缀严筛掉，本歌时长对齐
        val text = "{'abslist':[" +
            "{'AARTIST':'','ARTIST':'华语群星','DURATION':'303'," +
            "'MUSICRID':'MUSIC_101','SONGNAME':'演员&nbsp;(Live)'," +
            "'mvpayinfo':{'vid':'201'}}," +
            "{'AARTIST':'','ARTIST':'薛之谦','DURATION':'261'," +
            "'MUSICRID':'MUSIC_102','SONGNAME':'演员'," +
            "'mvpayinfo':{'vid':'202'}}]}"
        assertEquals(listOf("102", "202"), parseKuwoMvIds(text, song))
        assertEquals(
            "https://cdn-a.test/mv.mp4",
            parseKuwoMvPlayUrl(
                root("""{"success":true,"data":{"url":"https://cdn-a.test/mv.mp4"}}"""),
            ),
        )
        assertNull(parseKuwoMvPlayUrl(root("""{"success":false}""")))
    }

    @Test
    fun jooxQishuiOwnMvFieldOnly() {
        assertEquals(
            "https://cdn-a.test/joox.mp4",
            parseOwnMvUrl(root("""{"mvUrl":"https://cdn-a.test/joox.mp4"}""")),
        )
        assertEquals(
            "https://cdn-a.test/qishui.mp4",
            parseOwnMvUrl(
                root("""{"track":{"vid":"track-a","mv":{"url":"https://cdn-a.test/qishui.mp4"}}}"""),
            ),
        )
        // 汽水 vid 是音频载体不是 MV，没有 mv 字段如实判无
        assertNull(parseOwnMvUrl(root("""{"track":{"vid":"track-a"}}""")))
    }
}
