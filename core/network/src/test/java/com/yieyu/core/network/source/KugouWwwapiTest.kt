package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 酷狗 wwwapi songinfo 签名与解析纯函数。
 * 匿名实测形态（2026-12-11）：status=0、err_code=30020 SSA 风控，
 * data 无 play_url；成功形态按公开 Web 协议，VIP 出链待真机验证。
 */
class KugouWwwapiTest {

    private val json = Json { ignoreUnknownKeys = true }
    private fun obj(text: String) = json.parseToJsonElement(text).jsonObject

    @Test
    fun signedUrl_signatureMatchesWebProtocol() {
        val url = KugouWwwapi.signedUrl(
            encodeAlbumAudioId = "32100650",
            dfid = "test-dfid",
            token = "test-token",
            userid = "12345",
            clientTimeMs = 1_700_000_000_000L,
            mid = "0123456789abcdef0123456789abcdef",
            uuid = "fedcba9876543210fedcba9876543210",
        )
        assertTrue(url.startsWith("https://wwwapi.kugou.com/play/songinfo?"))
        assertTrue(url.contains("encode_album_audio_id=32100650"))
        // 盐 + 排序后 k=v 拼接 + 盐，MD5 大写（独立脚本算出的向量）
        assertTrue(url.contains("signature=9F89D6AC1263B17C862116CE08C956A3"))
    }

    @Test
    fun encodeAlbumAudioId_altIdShapesAndMissingDegrades() {
        // 搜索/歌单给的数字 album_audio_id 与 Web 编码形态都透传
        assertEquals("32100650", KugouWwwapi.encodeAlbumAudioIdOrNull("32100650"))
        assertEquals("32100650", KugouWwwapi.encodeAlbumAudioIdOrNull(" 32100650 "))
        assertEquals("jv8xK2abc", KugouWwwapi.encodeAlbumAudioIdOrNull("jv8xK2abc"))
        // 缺失/占位/脏形态一律不可用，调用方降级 playInfo 不发空值
        assertNull(KugouWwwapi.encodeAlbumAudioIdOrNull(null))
        assertNull(KugouWwwapi.encodeAlbumAudioIdOrNull(""))
        assertNull(KugouWwwapi.encodeAlbumAudioIdOrNull("   "))
        assertNull(KugouWwwapi.encodeAlbumAudioIdOrNull("0"))
        assertNull(KugouWwwapi.encodeAlbumAudioIdOrNull("12 34"))
        assertNull(KugouWwwapi.encodeAlbumAudioIdOrNull("a/b?c=d"))
    }

    @Test
    fun signedUrl_blankEncodeId_refused() {
        // 签名入口兜底：空/占位 id 直接拒绝，不拼注定被打回的请求
        for (bad in listOf("", "0", "  ")) {
            assertThrows(IllegalArgumentException::class.java) {
                KugouWwwapi.signedUrl(
                    encodeAlbumAudioId = bad,
                    dfid = "-",
                    token = "",
                    userid = "0",
                )
            }
        }
    }

    @Test
    fun songInfo_ssaRejected_noUrlKeepsErrCode() {
        // 匿名实测形态：SSA 风控，无 play_url，上层据此回退 playInfo
        val root = obj(
            """{"status":0,"err_code":30020,"data":{"SSA-CODE":"x",""" +
                """"SSA-HMID":"y","is_publish":1,"privilege":0}}""",
        )
        val result = parseKugouSongInfo(root, expectedDurationMs = 269_000L)
        assertNull(result.resolved)
        assertEquals(30020, result.errCode)
    }

    @Test
    fun songInfo_paidNoPrivilege_noUrl() {
        val root = obj(
            """{"status":0,"err_code":0,"data":{"play_url":"","privilege":10}}""",
        )
        val result = parseKugouSongInfo(root, expectedDurationMs = 269_000L)
        assertNull(result.resolved)
        assertEquals(0, result.errCode)
    }

    @Test
    fun songInfo_highBitrate_urlAndQuality() {
        val root = obj(
            """{"status":1,"err_code":0,"data":{"bitrate":320,"timelength":269000,""" +
                """"play_url":"http://fs.w.kugou.com/abc/song.mp3"}}""",
        )
        val resolved = parseKugouSongInfo(root, expectedDurationMs = 269_000L).resolved
        assertEquals("https://fs.w.kugou.com/abc/song.mp3", resolved?.url)
        assertEquals(AudioQuality.HIGH, resolved?.quality)
        assertEquals("http://fs.w.kugou.com/abc/song.mp3", resolved?.fallbackUrl)
    }

    @Test
    fun songInfo_flacExtension_flacQuality() {
        val root = obj(
            """{"status":1,"err_code":0,"data":{"bitrate":0,"timelength":269000,""" +
                """"play_url":"https://fs.w.kugou.com/abc/song.flac?x=1"}}""",
        )
        val resolved = parseKugouSongInfo(root, expectedDurationMs = 269_000L).resolved
        assertEquals(AudioQuality.FLAC, resolved?.quality)
    }

    @Test
    fun songInfo_previewLength_rejected() {
        // 试听流不冒充全曲：timelength 明显短于曲目时长按拒绝处理
        val root = obj(
            """{"status":1,"err_code":0,"data":{"bitrate":320,"timelength":30000,""" +
                """"play_url":"https://fs.w.kugou.com/abc/preview.mp3"}}""",
        )
        assertNull(parseKugouSongInfo(root, expectedDurationMs = 269_000L).resolved)
    }
}
