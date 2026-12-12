package com.yieyu.core.player.audio

import com.yieyu.core.player.UrlNotReadyException
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeaderAwareDataSourcesTest {

    @Test
    fun explicitUserAgent_winsOverDefault() {
        val resolved = RequestHeaderPolicy.resolve(
            headers = mapOf(
                "User-Agent" to "Bilibili/1.0",
                "Referer" to "https://www.bilibili.com/",
            ),
            fallbackUserAgent = "DefaultUA/1.0",
        )
        assertEquals("Bilibili/1.0", resolved.userAgent)
        // UA 摘出后其余头原样保留，properties 里不再有 UA 防重复头
        assertEquals(mapOf("Referer" to "https://www.bilibili.com/"), resolved.properties)
    }

    @Test
    fun explicitUserAgent_caseInsensitiveAndDeduped() {
        val resolved = RequestHeaderPolicy.resolve(
            headers = linkedMapOf(
                "user-agent" to "First/1.0",
                "USER-AGENT" to "Second/2.0",
                "Cookie" to "a=b",
            ),
            fallbackUserAgent = "DefaultUA/1.0",
        )
        assertEquals("First/1.0", resolved.userAgent)
        assertEquals(mapOf("Cookie" to "a=b"), resolved.properties)
    }

    @Test
    fun noOrBlankUserAgent_fallsBackToDefault() {
        assertEquals(
            "DefaultUA/1.0",
            RequestHeaderPolicy.resolve(
                mapOf("Referer" to "https://x/"),
                "DefaultUA/1.0",
            ).userAgent,
        )
        val blank = RequestHeaderPolicy.resolve(
            mapOf("User-Agent" to "  "),
            "DefaultUA/1.0",
        )
        assertEquals("DefaultUA/1.0", blank.userAgent)
        assertTrue(blank.properties.isEmpty())
    }

    @Test
    fun legacyStreamingPolicy_matchesOldPlayableDefaults() {
        // 旧版（ad58da5）拉流：跨协议重定向跟随 + 连接 20s / 读 25s。
        // 秒播批关重定向、压超时后真机放不了歌，钉住旧值防再漂移。
        assertTrue(LegacyStreamingPolicy.ALLOW_CROSS_PROTOCOL_REDIRECTS)
        assertEquals(20_000, LegacyStreamingPolicy.CONNECT_TIMEOUT_MS)
        assertEquals(25_000, LegacyStreamingPolicy.READ_TIMEOUT_MS)
    }

    @Test
    fun backupToTry_onlyOnceDifferentHttpUrl() {
        assertEquals(
            "https://cdn-b/x.m4a",
            BackupUrlPolicy.backupToTry(
                "https://cdn-a/x.m4a", "https://cdn-b/x.m4a", alreadyTried = false,
            ),
        )
        // 已切过一次：不再切，备用链失败原样上抛进自愈链
        assertNull(
            BackupUrlPolicy.backupToTry(
                "https://cdn-a/x.m4a", "https://cdn-b/x.m4a", alreadyTried = true,
            ),
        )
        // 备用与主链相同 / 为空 / 非 http：不切
        assertNull(
            BackupUrlPolicy.backupToTry(
                "https://cdn-a/x.m4a", "https://cdn-a/x.m4a", alreadyTried = false,
            ),
        )
        assertNull(BackupUrlPolicy.backupToTry("https://cdn-a/x.m4a", null, false))
        assertNull(BackupUrlPolicy.backupToTry("https://cdn-a/x.m4a", "  ", false))
        assertNull(
            BackupUrlPolicy.backupToTry("https://cdn-a/x.m4a", "file:///x.m4a", false),
        )
    }

    @Test
    fun switchableFailure_ioOnlyNotUrlNotReady() {
        assertTrue(BackupUrlPolicy.isSwitchableFailure(IOException("HTTP 403")))
        // 懒解析未就绪走 warmUp 重解析，切备用链会掩盖它
        assertFalse(
            BackupUrlPolicy.isSwitchableFailure(UrlNotReadyException("NETEASE|1")),
        )
        assertFalse(BackupUrlPolicy.isSwitchableFailure(IllegalStateException("x")))
    }

    /** 记录 proceed 收到的请求，返回罐头响应 */
    private class FakeChain(private val request: Request) : Interceptor.Chain {
        var proceeded: Request? = null
        override fun request(): Request = request
        override fun proceed(request: Request): Response {
            proceeded = request
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("".toResponseBody("audio/mpeg".toMediaType()))
                .build()
        }
        override fun connection(): Connection? = null
        override fun call(): Call = throw UnsupportedOperationException()
        override fun connectTimeoutMillis(): Int = 0
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 0
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 0
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }

    @Test
    fun playbackCleartext_localHttpPassesPublicHttpNeedsOptIn() {
        // 本地网关直链：开关关着也放行
        val local = FakeChain(Request.Builder().url("http://127.0.0.1:1101/song.mp3").build())
        PlaybackCleartextInterceptor { false }.intercept(local)
        assertNotNull(local.proceeded)

        val lan = FakeChain(Request.Builder().url("http://192.168.1.10:1101/song.mp3").build())
        PlaybackCleartextInterceptor { false }.intercept(lan)
        assertNotNull(lan.proceeded)

        // 公网 http 直链：开关关着拦下（此前播放 client 摘了全部拦截器，绕过开关）
        val blocked = FakeChain(Request.Builder().url("http://cdn.example.com/song.mp3").build())
        try {
            PlaybackCleartextInterceptor { false }.intercept(blocked)
            fail("公网 http 直链默认应拦截")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("允许明文 http"))
        }
        assertNull(blocked.proceeded)

        // 开关打开后公网 http 放行；https 永远放行
        val allowed = FakeChain(Request.Builder().url("http://cdn.example.com/song.mp3").build())
        PlaybackCleartextInterceptor { true }.intercept(allowed)
        assertNotNull(allowed.proceeded)

        val https = FakeChain(Request.Builder().url("https://cdn.example.com/song.mp3").build())
        PlaybackCleartextInterceptor { false }.intercept(https)
        assertNotNull(https.proceeded)
    }
}
