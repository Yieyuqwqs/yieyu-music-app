package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.network.account.parseBilibiliCollectedFolders
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
* 哔哩播放补齐：分P / qn·fnval 档位 / dash flac·dolby 节点 / 收藏的收藏夹。
* 样本形态来自 2026-12-11 匿名实测（pagelist 70P、dash 三档 AAC、
* flac/dolby 节点存在但 audio=null）；登录后才下发的流按官方结构构造，
* 待真机验证。
*/
class BilibiliPlayTest {

private val json = Json { ignoreUnknownKeys = true}
private fun obj(text: String) = json.parseToJsonElement(text).jsonObject

// ------------------------------------------------------------ 分P id 形态

@Test
fun bilibiliId_defaultFirstPageAndSelectedPage() {
assertEquals("BV1Vx41157o7" to 1, bilibiliIdParts("BV1Vx41157o7"))
assertEquals("BV1Vx41157o7" to 3, bilibiliIdParts("BV1Vx41157o7#3"))
assertNull(bilibiliIdParts("BV1Vx41157o7#0"))
assertNull(bilibiliIdParts("12345"))
assertNull(bilibiliIdParts(""))
assertEquals("BV1Vx41157o7", bilibiliPartSongId("BV1Vx41157o7", 1))
assertEquals("BV1Vx41157o7#3", bilibiliPartSongId("BV1Vx41157o7", 3))
}

@Test
fun pagelist_parsePagesSortedWithPartAndDuration() {
// 实测形态：BV1Vx41157o7 共 70P，前两P如下
val root = obj(
"""{"code":0,"message":"OK","data":[""" +
"""{"cid":28283117,"page":2,"part":"oh boy","duration":205},""" +
"""{"cid":27164746,"page":1,"part":"peek a boo","duration":210}]}""",
)
val pages = parseBilibiliPagelist(root)
assertEquals(listOf(1, 2), pages.map { it.page})
assertEquals(27164746L, pages[0].cid)
assertEquals("oh boy", pages[1].part)
assertEquals(205_000L, pages[1].durationMs)
assertEquals(27164746L, parseBilibiliCid(root))
assertTrue(parseBilibiliPagelist(obj("""{"code":-404,"data":null}""")).isEmpty())
}

@Test
fun partSong_variantCarriesPageTitleAndDuration() {
val song = Song(
id = "BV1Vx41157o7",
title = "红贝贝歌曲钢琴版合集",
artist = "UP主",
durationMs = 18_609_000L,
source = MusicPlatform.BILIBILI,
platformAltId = "16656832",
)
val pages = parseBilibiliPagelist(
obj(
"""{"code":0,"data":[{"cid":27164746,"page":1,"part":"peek a boo","duration":210},""" +
"""{"cid":28283117,"page":2,"part":"oh boy","duration":205}]}""",
),
)
val first = bilibiliPartSong(song, "BV1Vx41157o7", pages[0])
// P1 id 不带后缀，与搜索/收藏夹老数据同形；标题换分P名、原标题进专辑位
assertEquals("BV1Vx41157o7", first.id)
assertEquals("peek a boo", first.title)
assertEquals("红贝贝歌曲钢琴版合集", first.album)
assertEquals(210_000L, first.durationMs)
assertEquals("16656832", first.platformAltId)
val second = bilibiliPartSong(song, "BV1Vx41157o7", pages[1])
assertEquals("BV1Vx41157o7#2", second.id)
assertEquals("oh boy", second.title)
}

// ------------------------------------------------------------ qn / fnval 档位

@Test
fun playParams_byQualityTier() {
assertEquals(
BilibiliPlayParams(qn = 32, fnval = 16, fourk = 0),
bilibiliPlayParams(AudioQuality.STANDARD),
)
assertEquals(
BilibiliPlayParams(qn = 64, fnval = 16, fourk = 0),
bilibiliPlayParams(AudioQuality.HIGH),
)
// FLAC 及以上带杜比音频位(256)请求 Hi-Res/杜比节点：16|256=272
assertEquals(272, bilibiliPlayParams(AudioQuality.FLAC).fnval)
assertEquals(80, bilibiliPlayParams(AudioQuality.FLAC).qn)
assertEquals(272, bilibiliPlayParams(AudioQuality.FLAC_24BIT).fnval)
assertEquals(112, bilibiliPlayParams(AudioQuality.FLAC_24BIT).qn)
val master = bilibiliPlayParams(AudioQuality.MASTER)
assertEquals(120, master.qn)
assertEquals(1, master.fourk)
assertEquals(272, master.fnval)
}

// ------------------------------------------------------------ dash 节点挑选

private fun dashRoot(extraNodes: String): String =
"""{"code":0,"data":{"dash":{"duration":270,"audio":[""" +
"""{"id":30232,"bandwidth":82687,"codecs":"mp4a.40.2","baseUrl":"https://cdn.example/132.m4s?deadline=1797000000"},""" +
"""{"id":30280,"bandwidth":184052,"codecs":"mp4a.40.2","baseUrl":"https://cdn.example/192.m4s?deadline=1797000000"},""" +
"""{"id":30216,"bandwidth":65698,"codecs":"mp4a.40.2","baseUrl":"https://cdn.example/64.m4s"}]""" +
extraNodes + "}}}"

@Test
fun dash_anonymousEmptyFlacDolbyNodes_fallBackToAac() {
// 匿名实测：flac{display:true,audio:null}、dolby{type:0,audio:null}
val root = obj(
dashRoot(""","dolby":{"type":0,"audio":null},"flac":{"display":true,"audio":null}"""),
)
val master = parseBilibiliDashAudio(root, AudioQuality.MASTER)
assertEquals("https://cdn.example/192.m4s?deadline=1797000000", master?.url)
assertEquals(AudioQuality.HIGH, master?.quality)
assertEquals("https://www.bilibili.com/", master?.headers?.get("Referer"))
assertEquals(1797000000000L, master?.expiresAtMs)
val standard = parseBilibiliDashAudio(root, AudioQuality.STANDARD)
assertEquals("https://cdn.example/132.m4s?deadline=1797000000", standard?.url)
assertEquals(AudioQuality.STANDARD, standard?.quality)
}

@Test
fun dash_flacNode_pickedForLosslessTiersOnly() {
// 登录大会员后 dash.flac.audio 下发 30251（官方结构，待真机验证）
val root = obj(
dashRoot(
""","dolby":{"type":0,"audio":null},"flac":{"display":true,"audio":""" +
"""{"id":30251,"bandwidth":1411200,"codecs":"fLaC","mimeType":"audio/flac",""" +
""""baseUrl":"https://cdn.example/hires.m4s?deadline=1797000000"}}""",
),
)
for (tier in listOf(
AudioQuality.FLAC,
AudioQuality.FLAC_24BIT,
AudioQuality.MASTER,
)) {
val resolved = parseBilibiliDashAudio(root, tier)
assertEquals("https://cdn.example/hires.m4s?deadline=1797000000", resolved?.url)
assertEquals(AudioQuality.FLAC_24BIT, resolved?.quality)
}
// HIGH 不越档拿 FLAC（省流量，档位语义不含糊）
val high = parseBilibiliDashAudio(root, AudioQuality.HIGH)
assertEquals("https://cdn.example/192.m4s?deadline=1797000000", high?.url)
}

@Test
fun dash_dolbyNode_topTiersOnlyAndReportedHonestly() {
// dash.dolby.audio 下发 30250 杜比全景声（官方结构，待真机验证）
val root = obj(
dashRoot(
""","dolby":{"type":1,"audio":[{"id":30250,"bandwidth":448000,""" +
""""codecs":"ec-3","baseUrl":"https://cdn.example/dolby.m4s"}]},""" +
""""flac":{"display":false,"audio":null}""",
),
)
val master = parseBilibiliDashAudio(root, AudioQuality.MASTER)
assertEquals("https://cdn.example/dolby.m4s", master?.url)
// 杜比是有损 E-AC-3，只报 HIGH 不冒充无损
assertEquals(AudioQuality.HIGH, master?.quality)
// FLAC 档不拿杜比冒充无损：有 AAC 就降 AAC
val flac = parseBilibiliDashAudio(root, AudioQuality.FLAC)
assertEquals("https://cdn.example/192.m4s?deadline=1797000000", flac?.url)
// STANDARD 仍是约 128k AAC
val standard = parseBilibiliDashAudio(root, AudioQuality.STANDARD)
assertEquals("https://cdn.example/132.m4s?deadline=1797000000", standard?.url)
}


// ------------------------------------------------------------ 接口 code 报错

@Test
fun apiError_pagelistCodesDistinguishedNotAll404() {
// 风控/权限/参数错/下架/限流/未登录按真实 code 分开报，不吞成 404
val cases = listOf(
Triple(-403, 403, "拒绝访问"),
Triple(-412, 403, "风控拦截"),
Triple(-404, 404, "不存在或已下架"),
Triple(-400, 400, "参数错误"),
Triple(-101, 401, "未登录"),
Triple(-509, 429, "过于频繁"),
Triple(-799, 429, "过于频繁"),
Triple(-999, 502, "接口返回错误"),
)
for ((code, errorCode, word) in cases) {
val error = bilibiliApiError(
obj("""{"code":$code,"message":"服务端提示","data":null}"""),
"分P接口",
)
assertEquals("code=$code", errorCode, error?.code)
assertTrue("code=$code", error?.message?.contains("code=$code") == true)
assertTrue("code=$code", error?.message?.contains(word) == true)
assertTrue("code=$code", error?.message?.contains("服务端提示") == true)
}
// code=0/缺失不是错误；message=0 占位不进文案
assertNull(bilibiliApiError(obj("""{"code":0,"message":"0","data":[]}"""), "分P接口"))
assertNull(bilibiliApiError(obj("""{"data":[]}"""), "分P接口"))
val noMessage = bilibiliApiError(obj("""{"code":-404,"message":"0"}"""), "分P接口")
assertTrue(noMessage?.message?.contains("，0") == false)
}

@Test
fun dash_backupUrlSnakeCaseAndHeaders() {
// backup_url 蛇形字段也认；直链头带桌面 UA + Referer
val root = obj(
"""{"code":0,"data":{"dash":{"audio":[""" +
"""{"id":30280,"bandwidth":184052,"codecs":"mp4a.40.2",""" +
""""baseUrl":"https://cdn.example/192.m4s",""" +
""""backup_url":["https://cdn2.example/192.m4s"]}]}}}""",
)
val resolved = parseBilibiliDashAudio(root, AudioQuality.HIGH)
assertEquals("https://cdn2.example/192.m4s", resolved?.backupUrl)
assertEquals(BILIBILI_DESKTOP_HEADERS, resolved?.headers)
}

// ------------------------------------------------------------ 收藏的收藏夹

@Test
fun collectedFolders_parseWithCreator() {
// collected/list 官方结构（匿名实测 data=null，登录后待真机验证）
val root = obj(
"""{"code":0,"data":{"count":2,"has_more":false,"list":[""" +
"""{"id":888,"fid":123,"mid":999,"attr":0,"title":"别人的钢琴收藏",""" +
""""media_count":42,"cover":"http://i.example/c.jpg","intro":"好听",""" +
""""upper":{"mid":999,"name":"收藏夹主人"}},""" +
"""{"id":0,"title":"坏条目","media_count":1}]}}""",
)
val playlists = parseBilibiliCollectedFolders(root)
assertEquals(1, playlists.size)
assertEquals("888", playlists[0].id)
assertEquals("别人的钢琴收藏", playlists[0].name)
assertEquals(42, playlists[0].trackCount)
assertEquals("收藏夹主人", playlists[0].creator)
assertEquals("https://i.example/c.jpg", playlists[0].coverUrl)
// 匿名形态 data=null 不崩、回空
assertTrue(
parseBilibiliCollectedFolders(obj("""{"code":0,"data":null}""")).isEmpty(),
)
}
}
