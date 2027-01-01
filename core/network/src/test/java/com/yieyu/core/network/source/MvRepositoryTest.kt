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
            "https://vod.example.com/mv.mp4",
            parseNeteaseMvUrl(
                root("""{"code":200,"data":{"url":"https://vod.example.com/mv.mp4","r":720}}"""),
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
                  "sd":{"downurl":"https://cdn.example.com/sd.mp4"},
                  "rq":{"downurl":"https://cdn.example.com/rq.mp4"}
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
                    {"id":80,"height":1080,"bandwidth":3000000,"baseUrl":"https://cdn.example.com/v1080.m4s"},
                    {"id":64,"height":720,"bandwidth":1500000,"baseUrl":"https://cdn.example.com/v720.m4s"}
                  ],
                  "audio":[
                    {"id":30280,"bandwidth":192000,"codecs":"mp4a","baseUrl":"https://cdn.example.com/a.m4s"}
                  ]
                }}}""",
            ),
            "演员",
        )
        assertEquals(listOf("1080p", "720p"), stream?.options?.map { it.label })
        assertEquals("https://cdn.example.com/a.m4s", stream?.audioUrl)
    }

    @Test
    fun qqDetailAndSmartboxVidStrict() {
        val song = Song(
            id = "001Qu4I30eVFYb", title = "演员", artist = "薛之谦",
            source = MusicPlatform.QQ,
        )
        assertEquals(
            "o0016t2ucce",
            parseQqDetailMvVid(
                root("""{"data":[{"name":"演员","mv":{"vid":"o0016t2ucce"}}]}"""),
            ),
        )
        assertNull(
            parseQqDetailMvVid(root("""{"data":[{"name":"演员","mv":{"vid":""}}]}""")),
        )
        // smartbox 实测形态：MV 组 name/singer/vid，严配歌名歌手，合唱版不冒充
        val smartbox = root(
            """{"data":{"mv":{"itemlist":[
              {"name":"演员","singer":"薛之谦/王二妮","vid":"f0034zt5oc7"},
              {"name":"演员","singer":"薛之谦","vid":"o0016t2ucce"}
            ]}}}""",
        )
        assertEquals("o0016t2ucce", parseQqSmartboxMvVid(smartbox, song))
    }

    @Test
    fun qqMvUrlsOptions() {
        val root = root(
            """{"req_0":{"data":{"o0016t2ucce":{"mp4":[
              {"filetype":10,"freeflow_url":["https://cdn.example.com/sd.mp4"]},
              {"filetype":40,"freeflow_url":[],"url":["https://cdn.example.com/hd.mp4"]},
              {"filetype":70,"freeflow_url":[],"url":[]}
            ]}}}}""",
        )
        val options = parseQqMvOptions(root, "o0016t2ucce")
        assertEquals(
            listOf("https://cdn.example.com/hd.mp4", "https://cdn.example.com/sd.mp4"),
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
            "'MUSICRID':'MUSIC_54919449','SONGNAME':'演员&nbsp;(Live)'," +
            "'mvpayinfo':{'vid':'17788549'}}," +
            "{'AARTIST':'','ARTIST':'薛之谦','DURATION':'261'," +
            "'MUSICRID':'MUSIC_6468891','SONGNAME':'演员'," +
            "'mvpayinfo':{'vid':'8078350'}}]}"
        assertEquals(listOf("6468891", "8078350"), parseKuwoMvIds(text, song))
        assertEquals(
            "https://cdn.example.com/mv.mp4",
            parseKuwoMvPlayUrl(
                root("""{"success":true,"data":{"url":"https://cdn.example.com/mv.mp4"}}"""),
            ),
        )
        assertNull(parseKuwoMvPlayUrl(root("""{"success":false}""")))
    }

    @Test
    fun jooxQishuiOwnMvFieldOnly() {
        assertEquals(
            "https://cdn.example.com/joox.mp4",
            parseOwnMvUrl(root("""{"mvUrl":"https://cdn.example.com/joox.mp4"}""")),
        )
        assertEquals(
            "https://cdn.example.com/qishui.mp4",
            parseOwnMvUrl(
                root("""{"track":{"vid":"v10ad6g5","mv":{"url":"https://cdn.example.com/qishui.mp4"}}}"""),
            ),
        )
        // 汽水 vid 是音频载体不是 MV，没有 mv 字段如实判无
        assertNull(parseOwnMvUrl(root("""{"track":{"vid":"v10ad6g5"}}""")))
    }
}
