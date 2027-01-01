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
            7L,
            parseNeteaseMvId(root("""{"songs":[{"name":"曲目甲","mvid":7}]}""")),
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
            id = "h", title = "曲目甲", artist = "歌手甲", source = MusicPlatform.KUGOU,
        )
        val search = root(
            """{"data":{"lists":[
              {"MvName":"曲目甲","SingerName":"歌手甲","MvHash":"SHORT","IsOfficial":0},
              {"MvName":"曲目甲","SingerName":"歌手甲","MvHash":"OFFICIAL","IsOfficial":1}
            ]}}""",
        )
        assertEquals("OFFICIAL", parseKugouOfficialMvHash(search, song))
        val live = root(
            """{"data":{"lists":[
              {"MvName":"曲目甲 (Live)","SingerName":"歌手甲","MvHash":"LIVE","IsOfficial":1}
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
            "曲目甲",
        )
        assertEquals(listOf("1080p", "720p"), stream?.options?.map { it.label })
        assertEquals("https://cdn-a.test/a.m4s", stream?.audioUrl)
    }

    @Test
    fun qqDetailAndSmartboxVidStrict() {
        val song = Song(
            id = "a", title = "曲目甲", artist = "歌手甲",
            source = MusicPlatform.QQ,
        )
        assertEquals(
            "a",
            parseQqDetailMvVid(
                root("""{"data":[{"name":"曲目甲","mv":{"vid":"a"}}]}"""),
            ),
        )
        assertNull(
            parseQqDetailMvVid(root("""{"data":[{"name":"曲目甲","mv":{"vid":""}}]}""")),
        )
        val smartbox = root(
            """{"data":{"mv":{"itemlist":[
              {"name":"曲目甲","singer":"歌手甲/歌手乙","vid":"b"},
              {"name":"曲目甲","singer":"歌手甲","vid":"a"}
            ]}}}""",
        )
        assertEquals("a", parseQqSmartboxMvVid(smartbox, song))
    }

    @Test
    fun qqMvUrlsOptions() {
        val root = root(
            """{"req_0":{"data":{"a":{"mp4":[
              {"filetype":10,"freeflow_url":["https://cdn-a.test/sd.mp4"]},
              {"filetype":40,"freeflow_url":[],"url":["https://cdn-a.test/hd.mp4"]},
              {"filetype":70,"freeflow_url":[],"url":[]}
            ]}}}}""",
        )
        val options = parseQqMvOptions(root, "a")
        assertEquals(
            listOf("https://cdn-a.test/hd.mp4", "https://cdn-a.test/sd.mp4"),
            options.map { it.url },
        )
    }

    @Test
    fun kuwoVideoSearchStrictAndPlayUrl() {
        val song = Song(
            id = "1", title = "曲目甲", artist = "歌手甲",
            source = MusicPlatform.KUWO, durationMs = 261_000,
        )
        val text = "{'abslist':[" +
            "{'AARTIST':'','ARTIST':'歌手丙','DURATION':'303'," +
            "'MUSICRID':'MUSIC_1','SONGNAME':'曲目甲&nbsp;(Live)'," +
            "'mvpayinfo':{'vid':'3'}}," +
            "{'AARTIST':'','ARTIST':'歌手甲','DURATION':'261'," +
            "'MUSICRID':'MUSIC_2','SONGNAME':'曲目甲'," +
            "'mvpayinfo':{'vid':'4'}}]}"
        assertEquals(listOf("2", "4"), parseKuwoMvIds(text, song))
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
                root("""{"track":{"vid":"a","mv":{"url":"https://cdn-a.test/qishui.mp4"}}}"""),
            ),
        )
        assertNull(parseOwnMvUrl(root("""{"track":{"vid":"a"}}""")))
    }
}
