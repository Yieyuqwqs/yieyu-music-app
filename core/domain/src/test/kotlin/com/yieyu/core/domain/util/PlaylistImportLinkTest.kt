package com.yieyu.core.domain.util

import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistImportLinkTest {

@Test
fun neteaseShareLinks() {
val cases = listOf(
"https://music.163.com/#/playlist?id=3778678",
"https://music.163.com/playlist?id=3778678",
"https://music.163.com/playlist/3778678",
"https://y.music.163.com/m/playlist?id=3778678&userid=123",
"分享歌单 https://music.163.com/#/playlist?id=3778678&userid=123 来自网易云",
)
for (text in cases) {
assertEquals(
text,
PlaylistImportLink.Parsed(MusicPlatform.NETEASE, "3778678"),
PlaylistImportLinkParser.parse(text),
)
}
}

@Test
fun qqShareLinks() {
val cases = listOf(
"https://y.qq.com/n/ryqq/playlist/7011264340",
"https://y.qq.com/n/yqq/playlist/7011264340.html",
"https://i.y.qq.com/n2/m/share/details/taoge.html?id=7011264340",
"https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg?disstid=7011264340",
)
for (text in cases) {
assertEquals(
text,
PlaylistImportLink.Parsed(MusicPlatform.QQ, "7011264340"),
PlaylistImportLinkParser.parse(text),
)
}
}

@Test
fun bareIdNeedsPlatformChoice() {
assertEquals(
PlaylistImportLink.BareId("3778678"),
PlaylistImportLinkParser.parse(" 3778678 "),
)
}

@Test
fun shortLinkIsRecognized() {
val parsed = PlaylistImportLinkParser.parse("https://163cn.tv/AbCdEf")
assertTrue(parsed is PlaylistImportLink.ShortLink)
assertEquals(MusicPlatform.NETEASE, (parsed as PlaylistImportLink.ShortLink).platform)
}

@Test
fun songAndAlbumLinksRejectedWithReason() {
val song = PlaylistImportLinkParser.parse("https://music.163.com/#/song?id=123456")
assertTrue(song is PlaylistImportLink.Invalid)
assertTrue((song as PlaylistImportLink.Invalid).reason.contains("单曲"))

val qqSong = PlaylistImportLinkParser.parse("https://y.qq.com/n/ryqq/song/004EALe94Pdesa")
assertTrue(qqSong is PlaylistImportLink.Invalid)
}

@Test
fun kugouKuwoBilibiliPlaylistLinks() {
assertEquals(
PlaylistImportLink.Parsed(MusicPlatform.KUGOU, "123456"),
PlaylistImportLinkParser.parse("https://www.kugou.com/yy/special/single/123456.html"),
)
assertEquals(
PlaylistImportLink.Parsed(MusicPlatform.KUWO, "123456"),
PlaylistImportLinkParser.parse("https://www.kuwo.cn/playlist_detail/123456"),
)
assertEquals(
PlaylistImportLink.Parsed(MusicPlatform.BILIBILI, "123456"),
PlaylistImportLinkParser.parse("https://space.bilibili.com/999/favlist?fid=123456"),
)
assertEquals(
PlaylistImportLink.Parsed(MusicPlatform.BILIBILI, "123456"),
PlaylistImportLinkParser.parse("https://www.bilibili.com/list/ml123456"),
)
// 单曲/视频链接明确拒绝，不拿去查歌单
assertTrue(
PlaylistImportLinkParser.parse("https://www.kuwo.cn/play_detail/123")
is PlaylistImportLink.Invalid,
)
assertTrue(
PlaylistImportLinkParser.parse("https://www.bilibili.com/video/BV1xx411c7mD")
is PlaylistImportLink.Invalid,
)
}

@Test
fun otherPlatformAndGarbageRejected() {

assertTrue(PlaylistImportLinkParser.parse("") is PlaylistImportLink.Invalid)
assertTrue(PlaylistImportLinkParser.parse("随便一段话") is PlaylistImportLink.Invalid)
assertTrue(
PlaylistImportLinkParser.parse("https://example.com/playlist/123")
is PlaylistImportLink.Invalid,
)
}
}
