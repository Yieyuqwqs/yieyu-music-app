package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.util.CleartextGuard
import com.yieyu.core.domain.util.CleartextPolicy
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 脚本探活评分：喂真实格式的音频头字节形态（FLAC STREAMINFO /MP3 ID3+帧同步 /
 * M4A ftyp / OggS / HTML 错误页），断言识别与评分分层。网络探活本身靠真机，本地不冒充。 */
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
        // 实抓真实字节（2026-12-14 18:52 CST，哔哩直连链 BV1ng4y1g7ZS Range 读头前 64 字节，
        // 来源与 sha256 见 scripts/fixtures/README.md）。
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

    /** 基础客户端上的明文守卫替身：与 network 的 CleartextGuardInterceptor 同口径
     * （开关关、公网 http 抛 explain），只多带 [CleartextGuard] 标记供探活摘除。 */
    private class FakeBaseGuard : Interceptor, CleartextGuard {
        override fun intercept(chain: Interceptor.Chain): Response {
            val url = chain.request().url
            if (CleartextPolicy.shouldBlock(url.isHttps, false, url.host)) {
                throw IOException(CleartextPolicy.explain(url.toString()))
            }
            return chain.proceed(chain.request())
        }
    }

    /** 终端假应答：记录实际发出的地址，按 handler 给状态/头/体，不联网 */
    private class FakeTerminal(
        private val handler: (String) -> Triple<Int, Map<String, String>, ByteArray>,
    ) : Interceptor {
        val requested = mutableListOf<String>()
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requested += request.url.toString()
            val (code, headers, body) = handler(request.url.toString())
            val builder = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("fake")
                .body(body.toResponseBody("audio/mpeg".toMediaType()))
            headers.forEach { (name, value) -> builder.header(name, value) }
            return builder.build()
        }
    }

    private fun proberWith(terminal: FakeTerminal): ScriptHealthProber =
        ScriptHealthProber(
            OkHttpClient.Builder()
                .addInterceptor(FakeBaseGuard())
                .addNetworkInterceptor(FakeBaseGuard())
                .addInterceptor(terminal)
                .build(),
        )

    private fun audioOk(): Triple<Int, Map<String, String>, ByteArray> = Triple(
        206,
        mapOf(
            "Content-Type" to "audio/mpeg",
            "Content-Range" to "bytes 0-63/9600000",
        ),
        mp3Head(),
    )

    @Test
    fun probe_publicHttpNotBlockedByBaseGuard() = runBlocking {
        // 真机形态：基础守卫开关关着，探活仍须探到明文直链本身
        val terminal = FakeTerminal { audioOk() }
        val facts = proberWith(terminal)
            .probeFacts("http://m8.music.126.net/abc/song.mp3")
        assertEquals(206, facts.httpCode)
        assertEquals(
            listOf("http://m8.music.126.net/abc/song.mp3"),
            terminal.requested,
        )
    }

    @Test
    fun probe_httpOnlyCdnFallsBackToCleartext() = runBlocking {
        // https 升级版拉不动、原 http 可播：与真实拉流回退同口径，不判死好结果
        val terminal = FakeTerminal { url ->
            if (url.startsWith("https://")) {
                Triple(403, emptyMap(), ByteArray(0))
            } else {
                audioOk()
            }
        }
        val prober = proberWith(terminal)
        val facts = prober.probeFacts(
            "https://cdn.example.com/song.mp3",
            fallbackUrl = "http://cdn.example.com/song.mp3",
        )
        assertEquals(206, facts.httpCode)
        assertTrue(facts.viaCleartextFallback)
        assertEquals(
            listOf(
                "https://cdn.example.com/song.mp3",
                "http://cdn.example.com/song.mp3",
            ),
            terminal.requested,
        )
        val health = ScriptHealthScorer.score(facts, song, AudioQuality.HIGH)
        assertTrue(health.score >= 60)
        assertTrue(health.detail.contains("回退明文"))
    }

    @Test
    fun probe_httpsSuccessSkipsFallback() = runBlocking {
        val terminal = FakeTerminal { audioOk() }
        val facts = proberWith(terminal).probeFacts(
            "https://cdn.example.com/song.mp3",
            fallbackUrl = "http://cdn.example.com/song.mp3",
        )
        assertEquals(206, facts.httpCode)
        assertFalse(facts.viaCleartextFallback)
        assertEquals(listOf("https://cdn.example.com/song.mp3"), terminal.requested)
    }

    @Test
    fun probe_blockedAddressStillRejectedAfterGuardDetach() = runBlocking {
        // 摘基础守卫不放行封禁地址：元数据端点在发请求前就被拦
        val terminal = FakeTerminal { audioOk() }
        val facts = proberWith(terminal)
            .probeFacts("http://169.254.169.254/latest/meta-data/")
        assertEquals(0, facts.httpCode)
        assertTrue(facts.networkError!!.contains("封禁"))
        assertTrue(terminal.requested.isEmpty())
    }

    @Test
    fun probe_redirectDowngradeToHttpFollowed() = runBlocking {
        // 真实拉流跟随跨协议重定向，探活同口径
        val terminal = FakeTerminal { url ->
            if (url.startsWith("https://")) {
                Triple(
                    302,
                    mapOf("Location" to "http://cdn.example.com/song.mp3"),
                    ByteArray(0),
                )
            } else {
                audioOk()
            }
        }
        val facts = proberWith(terminal)
            .probeFacts("https://cdn.example.com/song.mp3")
        assertEquals(206, facts.httpCode)
        assertEquals(1, facts.redirectHops)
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
