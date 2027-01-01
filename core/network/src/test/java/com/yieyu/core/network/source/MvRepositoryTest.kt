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
}
