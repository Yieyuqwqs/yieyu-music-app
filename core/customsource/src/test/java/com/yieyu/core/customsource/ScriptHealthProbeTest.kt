package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 脚本探活评分：喂真实格式的音频头字节形态（FLAC STREAMINFO /
 * MP3 ID3+帧同步 / M4A ftyp / OggS / HTML 错误页），
 * 断言识别与评分分层。网络探活本身靠真机，本地不冒充。
 */
class ScriptHealthProbeTest {

    private val song = Song(
        id = "1",
        title = "夜航星",
        artist = "不才",
        durationMs = 240_000L,
        source = MusicPlatform.NETEASE,
    )

    /** fLaC + STREAMINFO 块头（真实 FLAC 文件头形态） */
    private fun flacHead(): ByteArray =
        "fLaC".toByteArray() + byteArrayOf(0x00, 0x00, 0x00, 0x22) +
            ByteArray(34) { 0x10 }

    /** ID3v2 头 + MPEG 帧同步（真实 MP3 文件头形态） */
    private fun mp3Head(): ByteArray =
        "ID3".toByteArray() + byteArrayOf(0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x21) +
            ByteArray(33) + byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00)

    /** size + ftyp + M4A 品牌（真实 M4A 文件头形态） */
    private fun m4aHead(): ByteArray =
        byteArrayOf(0x00, 0x00, 0x00, 0x20) + "ftypM4A ".toByteArray() +
            byteArrayOf(0x00, 0x00, 0x02, 0x00) + "M4A mp42".toByteArray()

    private fun facts(
        httpCode: Int = 206,
        head: ByteArray,
        totalBytes: Long? = 240L * 320_000L / 8L,
        contentType: String? = "audio/mpeg",
        elapsedMs: Long = 800L,
    ) = ScriptProbeFacts(
        httpCode = httpCode,
        redirectHops = 1,
        contentType = contentType,
        totalBytes = totalBytes,
        head = head,
        elapsedMs = elapsedMs,
    )

    @Test
    fun sniff_realHeaderShapes() {
        assertEquals(AudioHeadKind.FLAC, ScriptHealthScorer.sniffHead(flacHead()))
        assertEquals(AudioHeadKind.MP3, ScriptHealthScorer.sniffHead(mp3Head()))
        assertEquals(AudioHeadKind.M4A, ScriptHealthScorer.sniffHead(m4aHead()))
        assertEquals(
            AudioHeadKind.OGG,
            ScriptHealthScorer.sniffHead("OggS".toByteArray() + ByteArray(27)),
        )
        assertEquals(
            AudioHeadKind.UNKNOWN,
            ScriptHealthScorer.sniffHead("<!DOCTYPE html><html>".toByteArray()),
        )
        assertEquals(
            AudioHeadKind.UNKNOWN,
            ScriptHealthScorer.sniffHead(ByteArray(0)),
        )
    }

    @Test
    fun sniff_realCapturedDashAudioHead() {
        // 实抓真实字节（2026-12-14 18:52 CST，哔哩直连链
        // BV1ng4y1g7ZS Range 读头前 64 字节，来源与 sha256 见
        // scripts/fixtures/README.md）：ftyp iso5 + dash 盒，
        // 不是手工拼的魔数
        val head = byteArrayOf(
            0x00, 0x00, 0x00, 0x24, 0x66, 0x74, 0x79, 0x70,
            0x69, 0x73, 0x6F, 0x35, 0x00, 0x00, 0x00, 0x01,
            0x61, 0x76, 0x63, 0x31, 0x69, 0x73, 0x6F, 0x35,
            0x64, 0x73, 0x6D, 0x73, 0x6D, 0x73, 0x69, 0x78,
            0x64, 0x61, 0x73, 0x68, 0x00, 0x00, 0x00, 0x08,
            0x66, 0x72, 0x65, 0x65, 0x00, 0x00, 0x00, 0x4A,
            0x66, 0x72, 0x65, 0x65, 0x49, 0x73, 0x6F, 0x4D,
            0x65, 0x64, 0x69, 0x61, 0x20, 0x46, 0x69, 0x6C,
        )
        assertEquals(AudioHeadKind.M4A, ScriptHealthScorer.sniffHead(head))
        // 实抓事实评分：206 + M4A 头 + 总长 8507361/307 秒约 222kbps
        val health = ScriptHealthScorer.score(
            facts(
                httpCode = 206,
                head = head,
                totalBytes = 8_507_361L,
                contentType = "video/mp4",
                elapsedMs = 800L,
            ),
            song.copy(durationMs = 307_000L),
            AudioQuality.HIGH,
        )
        assertTrue(health.score >= 85)
        assertTrue(health.detail.contains("M4A"))
    }

    @Test
    fun score_healthyStreamScoresHigh() {
        val health = ScriptHealthScorer.score(facts(head = mp3Head()), song, AudioQuality.HIGH)
        assertTrue(health.score >= 85)
        assertEquals("健康", health.grade)
        assertTrue(health.detail.contains("MP3"))
    }

    @Test
    fun score_placeholderAndHttpFailureScoreLow() {
        val placeholder = ScriptHealthScorer.score(
            facts(
                head = "<!DOCTYPE html>".toByteArray(),
                totalBytes = 2_048L,
                contentType = "text/html",
            ),
            song,
            AudioQuality.HIGH,
        )
        assertTrue(placeholder.score < 60)
        assertTrue(placeholder.detail.contains("不是音频"))

        val failed = ScriptHealthScorer.score(
            facts(httpCode = 403, head = ByteArray(0), totalBytes = null),
            song,
            AudioQuality.HIGH,
        )
        assertTrue(failed.score < 35)
        assertEquals("不可用", failed.grade)
    }

    @Test
    fun sanitizeDetail_stripsSignedUrlPathAndQuery() {
        val raw = "connect failed https://cdn.example.com/a/b.flac" +
            "?sign=SECRET123&expires=999 timeout"
        val clean = sanitizeHealthDetail(raw)
        assertFalse(clean.contains("SECRET123"))
        assertFalse(clean.contains("/a/b.flac"))
        assertTrue(clean.contains("cdn.example.com"))
        assertTrue(clean.contains("timeout"))
    }

    @Test
    fun score_sizeDurationMismatchFlagged() {
        // 30 秒试听大小冒充 240 秒整曲：码率折算明显对不上
        val preview = ScriptHealthScorer.score(
            facts(head = mp3Head(), totalBytes = 30L * 128_000L / 8L),
            song,
            AudioQuality.HIGH,
        )
        assertTrue(preview.detail.contains("对不上"))
    }
}
