package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.util.SensitiveStrings
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 夜雨解析守卫：默认北京自有解析第一、金标网关兜底（夜雨 2026-12-23 拍板），自定义网关没填卡密如实报错；
 * 限流如实上抛、瞬时断连同档只重试一次、无串行锁。 */
class ResolveClientTest {

    private class FakeSettings(
        private val base: String,
        private val key: String = "",
        private val customized: Boolean = false,
        private val cardKey: String = "",
        private val inQuery: Boolean = false,
    ) : RemoteApiSettings {
        override fun baseUrl(): String = base
        override fun apiKey(): String = key
        override fun keyHeader(): String = RemoteApiSettings.DEFAULT_KEY_HEADER
        override fun keyInQuery(): Boolean = inQuery
        override fun isCustomized(): Boolean = customized
        override fun update(baseUrl: String, apiKey: String, keyHeader: String, keyInQuery: Boolean) = Unit
        override fun reset() = Unit
        override fun gatewayCardKey(): String = cardKey
    }

    private class RecordingGateway(
        private val handler: (Request, Int) -> Response,
    ) : Interceptor {
        val requests = CopyOnWriteArrayList<Request>()
        private val counter = AtomicInteger(0)

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests += request
            return handler(request, counter.incrementAndGet())
        }
    }

    private fun jsonResponse(request: Request, body: String, code: Int = 200): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    private fun client(
        settings: FakeSettings,
        gateway: RecordingGateway,
    ): ResolveClient = ResolveClient(
        client = OkHttpClient.Builder().addInterceptor(gateway).build(),
        json = Json { ignoreUnknownKeys = true },
        settings = settings,
    )

    private val lxOk =
        """{"code":0,"data":"https://cdn.example.com/a.mp3","ext":{"qual":"320k","expi":3600}}"""

    private val yieyuOk =
        """{"ok":true,"stream":{"url":"https://cdn.example.com/a.mp3","quality":"high","trial":false,"expires_in_seconds":3600,"bytes":123}}"""

    private fun bodyText(request: Request): String {
        val buffer = okio.Buffer()
        request.body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    @Test
    fun blankAddress_beijingFirst(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, yieyuOk) }
        val resolved = client(FakeSettings("", key = "user-key"), gateway)
            .resolve(
                MusicPlatform.NETEASE, "123", AudioQuality.HIGH,
                title = "山丘", artist = "李宗盛", durationSec = 406L,
            )
        assertEquals("https://cdn.example.com/a.mp3", resolved.url)
        assertEquals(AudioQuality.HIGH, resolved.quality)
        assertEquals(1, gateway.requests.size)
        assertEquals("POST", gateway.requests[0].method)
        assertEquals(18083, gateway.requests[0].url.port)
        assertEquals("/yieyu/v1/resolve", gateway.requests[0].url.encodedPath)
        assertTrue(bodyText(gateway.requests[0]).contains("\"title\":\"山丘\""))
    }

    @Test
    fun builtInGateway_requestCarriesPublicToken(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, yieyuOk) }
        val resolved = client(
            FakeSettings(
                SensitiveStrings.publicGatewayBase,
                key = SensitiveStrings.publicGatewayToken,
            ),
            gateway,
        ).resolve(MusicPlatform.NETEASE, "123", AudioQuality.HIGH)
        assertEquals("https://cdn.example.com/a.mp3", resolved.url)
        assertEquals(1, gateway.requests.size)
        assertEquals(18083, gateway.requests[0].url.port)
        assertEquals(
            SensitiveStrings.publicGatewayToken,
            gateway.requests[0].header(SensitiveStrings.yieyuKeyHeader),
        )
        assertNull(gateway.requests[0].url.queryParameter("key"))
    }

    @Test
    fun noKey_explicitErrorNoRequest(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, lxOk) }
        val error = runCatching {
            client(FakeSettings("http://127.0.0.1:1101", customized = true), gateway)
                .resolve(MusicPlatform.NETEASE, "123", AudioQuality.HIGH)
        }.exceptionOrNull()
        assertTrue(error is SourceError)
        assertEquals(401, (error as SourceError).code)
        assertTrue(error.message.contains("API KEY/卡密"))
        assertEquals(0, gateway.requests.size)
    }

    @Test
    fun blankAddress_cardKeyOnlyUsesBeijingFirst(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, yieyuOk) }
        val resolved = client(FakeSettings("", cardKey = "card-1"), gateway)
            .resolve(MusicPlatform.KUWO, "123", AudioQuality.HIGH)
        assertEquals("https://cdn.example.com/a.mp3", resolved.url)
        assertEquals(18083, gateway.requests[0].url.port)
        assertEquals("/yieyu/v1/resolve", gateway.requests[0].url.encodedPath)
        assertTrue(bodyText(gateway.requests[0]).contains("\"platform\":\"kuwo\""))
        assertEquals("card-1", gateway.requests[0].header(SensitiveStrings.yieyuKeyHeader))
        assertEquals(1, gateway.requests.size)
    }

    @Test
    fun builtInGateway_qqUsesOwnPlatformCode(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, yieyuOk) }
        val resolved = client(FakeSettings("", key = "user-key"), gateway)
            .resolve(MusicPlatform.QQ, "mid123", AudioQuality.HIGH)
        assertEquals("https://cdn.example.com/a.mp3", resolved.url)
        val body = bodyText(gateway.requests[0])
        assertTrue(body.contains("\"platform\":\"qq\""))
        assertTrue(body.contains("\"track_id\":\"mid123\""))
    }

    @Test
    fun builtInGateway_bilibiliHeadersPassThrough(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ ->
            jsonResponse(
                request,
                """{"ok":true,"stream":{"url":"https://cdn.example.com/b.m4s","quality":"standard","trial":false,"expires_in_seconds":600,"bytes":99,"headers":{"Referer":"https://www.bilibili.com/"}}}""",
            )
        }
        val resolved = client(FakeSettings("", key = "user-key"), gateway)
            .resolve(MusicPlatform.BILIBILI, "BV1xx", AudioQuality.MASTER)
        assertEquals("https://www.bilibili.com/", resolved.headers["Referer"])
        assertEquals(AudioQuality.STANDARD, resolved.quality)
        val body = bodyText(gateway.requests[0])
        assertTrue(body.contains("\"platform\":\"bilibili\""))
        assertTrue(body.contains("\"quality\":\"studio\""))
    }

    @Test
    fun customGateway_qqUnsupportedExplicit(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, lxOk) }
        val error = runCatching {
            client(
                FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true),
                gateway,
            ).resolve(MusicPlatform.QQ, "mid123", AudioQuality.HIGH)
        }.exceptionOrNull()
        assertTrue(error is SourceError)
        assertEquals(400, (error as SourceError).code)
        assertTrue(error.message.contains("个人登录直连"))
        assertEquals(0, gateway.requests.size)
    }

    @Test
    fun customAddress_lxDirectNoProbe(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, lxOk) }
        val resolved = client(
            FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true),
            gateway,
        ).resolve(MusicPlatform.NETEASE, "123", AudioQuality.HIGH)
        assertEquals("https://cdn.example.com/a.mp3", resolved.url)
        assertEquals(1, gateway.requests.size)
        val request = gateway.requests[0]
        assertEquals("GET", request.method)
        assertEquals("127.0.0.1", request.url.host)
        assertEquals("/api/v0/url/wy/123/320k", request.url.encodedPath)
        assertEquals("user-key", request.header("X-Request-Key"))
    }

    @Test
    fun lxRequest_carriesCrossSourceMetadata(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, lxOk) }
        client(
            FakeSettings(
                "http://127.0.0.1:1101",
                key = "user-key",
                customized = true,
                inQuery = true,
            ),
            gateway,
        ).resolve(
            MusicPlatform.NETEASE,
            "26598946",
            AudioQuality.MASTER,
            title = "山丘",
            artist = "李宗盛",
            durationSec = 406L,
        )
        assertEquals(1, gateway.requests.size)
        val url = gateway.requests[0].url
        assertEquals("山丘", url.queryParameter("title"))
        assertEquals("李宗盛", url.queryParameter("artist"))
        assertEquals("406", url.queryParameter("duration"))
        assertEquals("user-key", url.queryParameter("key"))
        assertTrue(url.encodedQuery.orEmpty().contains("title=%E5%B1%B1%E4%B8%98"))
    }

    @Test
    fun customAddress_relativeProxyData_resolvedAgainstBase(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ ->
            jsonResponse(
                request,
                """{"code":200,"data":"/api/v1/file/kg/abc.flac?sign=x","ext":{"qual":"flac"}}""",
            )
        }
        val resolved = client(
            FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true),
            gateway,
        ).resolve(MusicPlatform.KUGOU, "ABCDEF0123", AudioQuality.FLAC_24BIT)
        assertEquals("http://127.0.0.1:1101/api/v1/file/kg/abc.flac?sign=x", resolved.url)
        assertEquals(1, gateway.requests.size)
        assertEquals("/api/v0/url/kg/abcdef0123/flac24bit", gateway.requests[0].url.encodedPath)
    }

    @Test
    fun customAddress_qqUnsupportedByLx(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, lxOk) }
        val error = runCatching {
            client(FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true), gateway)
                .resolve(MusicPlatform.QQ, "mid123", AudioQuality.HIGH)
        }.exceptionOrNull()
        assertTrue(error is SourceError)
        assertEquals(0, gateway.requests.size)
        assertTrue((error as SourceError).message.contains("个人登录直连"))
    }

    @Test
    fun rateLimited_throwsImmediatelyNoRetryNoLadder(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ ->
            jsonResponse(request, """{"code":429,"msg":"请求过于频繁，请稍后再试"}""")
        }
        val resolveClient = client(
            FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true), gateway,
        )
        repeat(2) {
            try {
                resolveClient.resolve(MusicPlatform.NETEASE, "123", AudioQuality.FLAC)
                fail("限流应如实上抛")
            } catch (e: SourceError) {
                assertEquals(429, e.code)
                assertTrue(e.isRateLimited)
            }
        }
        assertEquals(2, gateway.requests.size)
    }

    @Test
    fun transientDisconnect_retriesSameTierOnceThenSucceeds(): Unit = runBlocking {
        val gateway = RecordingGateway { request, attempt ->
            if (attempt == 1) throw SocketException("Connection reset")
            jsonResponse(request, lxOk)
        }
        val resolved = client(
            FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true), gateway,
        ).resolve(MusicPlatform.NETEASE, "123", AudioQuality.FLAC)
        assertEquals("https://cdn.example.com/a.mp3", resolved.url)
        assertEquals(2, gateway.requests.size)
        assertEquals(gateway.requests[0].url, gateway.requests[1].url)
    }

    @Test
    fun transientDisconnectTwice_stopsLadder(): Unit = runBlocking {
        val gateway = RecordingGateway { _, _ -> throw SocketException("Connection reset") }
        try {
            client(FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true), gateway)
                .resolve(MusicPlatform.NETEASE, "123", AudioQuality.FLAC)
            fail("瞬时断连重试一次仍失败应上抛")
        } catch (e: SourceError) {
            assertEquals(503, e.code)
        }
        assertEquals(2, gateway.requests.size)
    }

    @Test
    fun concurrentResolves_notSerialized(): Unit = runBlocking {
        val entered = CountDownLatch(2)
        val bothInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
        val gateway = RecordingGateway { request, _ ->
            entered.countDown()
            if (entered.await(2, TimeUnit.SECONDS)) bothInFlight.set(true)
            jsonResponse(request, lxOk)
        }
        val resolveClient = client(
            FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true), gateway,
        )
        val first = async(Dispatchers.Default) {
            resolveClient.resolve(MusicPlatform.NETEASE, "123", AudioQuality.HIGH)
        }
        val second = async(Dispatchers.Default) {
            resolveClient.resolve(MusicPlatform.NETEASE, "456", AudioQuality.HIGH)
        }
        assertEquals("https://cdn.example.com/a.mp3", first.await().url)
        assertEquals("https://cdn.example.com/a.mp3", second.await().url)
        assertEquals(2, gateway.requests.size)
        assertTrue("请求被串行锁堵住", bothInFlight.get())
    }

    @Test
    fun lxGateway_cardKeyWinsOverApiKeyHeaderAndQuery(): Unit = runBlocking {
        val headerGateway = RecordingGateway { request, _ -> jsonResponse(request, lxOk) }
        client(
            FakeSettings(
                "http://127.0.0.1:1101", key = "api-key",
                customized = true, cardKey = "card-1",
            ),
            headerGateway,
        ).resolve(MusicPlatform.NETEASE, "26598946", AudioQuality.FLAC)
        assertEquals("/api/v0/url/wy/26598946/flac", headerGateway.requests[0].url.encodedPath)
        assertEquals("card-1", headerGateway.requests[0].header("X-Request-Key"))
        assertNull(headerGateway.requests[0].url.queryParameter("key"))

        val queryGateway = RecordingGateway { request, _ -> jsonResponse(request, lxOk) }
        client(
            FakeSettings(
                "http://127.0.0.1:1101", customized = true, cardKey = "card-1", inQuery = true,
            ),
            queryGateway,
        ).resolve(MusicPlatform.KUWO, "123", AudioQuality.HIGH)
        assertEquals("/api/v0/url/kw/123/320k", queryGateway.requests[0].url.encodedPath)
        assertEquals("card-1", queryGateway.requests[0].url.queryParameter("key"))
        assertNull(queryGateway.requests[0].header("X-Request-Key"))
    }

    @Test
    fun lxGateway_errorAudioPlaceholderRejected(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ ->
            jsonResponse(
                request,
                """{"code":0,"data":"https://cdn.example.com/er/error.mp3","ext":{"qual":"128k"}}""",
            )
        }
        val error = runCatching {
            client(FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true), gateway)
                .resolve(MusicPlatform.NETEASE, "123", AudioQuality.STANDARD)
        }.exceptionOrNull()
        assertTrue(error is SourceError)
        assertEquals(1, gateway.requests.size)
    }

    @Test
    fun lxEkey_ignoredEncryptedFalseGold(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ ->
            jsonResponse(
                request,
                """{"code":0,"data":{"url":"https://cdn.example.com/a.m4a","ekey":"lx-key"},"ext":{"qual":"128k"}}""",
            )
        }
        val resolved = client(
            FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true), gateway,
        ).resolve(MusicPlatform.KUWO, "123", AudioQuality.STANDARD)
        assertEquals("https://cdn.example.com/a.m4a", resolved.url)
        assertNull(resolved.ekey)
        assertFalse(resolved.encrypted)
    }

    @Test
    fun masterUnavailable_tempDeferred_fullFlacWins(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "master" -> jsonResponse(request, """{"code":503,"msg":"Service Unavailable"}""", 503)
                "flac24bit" -> jsonResponse(
                    request,
                    """{"code":0,"data":"https://cdn.example.com/trial.mp3","ext":{"qual":"temp"}}""",
                )
                else -> jsonResponse(
                    request,
                    """{"code":0,"data":"https://cdn.example.com/full.flac","ext":{"qual":"flac"}}""",
                )
            }
        }
        val resolved = client(
            FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true), gateway,
        ).resolve(MusicPlatform.NETEASE, "436514312", AudioQuality.MASTER)
        assertEquals("https://cdn.example.com/full.flac", resolved.url)
        assertEquals(AudioQuality.FLAC, resolved.quality)
        assertFalse(resolved.trial)
        assertEquals(
            listOf("master", "flac24bit", "flac"),
            gateway.requests.map { it.url.encodedPath.substringAfterLast('/') },
        )
    }

    @Test
    fun onlyTempTiers_trialReturnedAsLastFallback(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ ->
            jsonResponse(
                request,
                """{"code":0,"data":"https://cdn.example.com/trial.mp3","ext":{"qual":"temp"}}""",
            )
        }
        val resolved = client(
            FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true), gateway,
        ).resolve(MusicPlatform.NETEASE, "436514312", AudioQuality.MASTER)
        assertEquals("https://cdn.example.com/trial.mp3", resolved.url)
        assertTrue(resolved.trial)
        assertEquals(5, gateway.requests.size)
    }

    @Test
    fun completeFirstTier_stopsWithoutLowerRequests(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ ->
            jsonResponse(
                request,
                """{"code":0,"data":"https://cdn.example.com/full.flac","ext":{"qual":"flac"}}""",
            )
        }
        val resolved = client(
            FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true), gateway,
        ).resolve(MusicPlatform.NETEASE, "436514312", AudioQuality.FLAC)
        assertEquals("https://cdn.example.com/full.flac", resolved.url)
        assertFalse(resolved.trial)
        assertEquals(1, gateway.requests.size)
    }

    @Test
    fun firstTierSuccess_stopsImmediatelyOneRequest(): Unit = runBlocking {
        // 验收：首链成功立刻停，不打第二档、不回头请求别的平台
        val external = RecordingGateway { request, _ -> jsonResponse(request, lxOk) }
        client(FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true), external)
            .resolve(MusicPlatform.KUGOU, "abcdef", AudioQuality.MASTER)
        assertEquals(1, external.requests.size)
        assertEquals("/api/v0/url/kg/abcdef/master", external.requests[0].url.encodedPath)
    }

    @Test
    fun beijingFails_fallbackToGolden(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ ->
            when (request.url.host) {
                "c.wwwweb.top" -> jsonResponse(request, lxOk)
                else -> jsonResponse(request, """{"code":502,"msg":"bad gateway"}""", 502)
            }
        }
        // 内置形态与真机一致：地址空回落内置、密钥是内置公开令牌
        val resolved = client(
            FakeSettings("", key = SensitiveStrings.publicGatewayToken), gateway,
        ).resolve(MusicPlatform.NETEASE, "123", AudioQuality.HIGH)
        assertEquals("https://cdn.example.com/a.mp3", resolved.url)
        assertEquals(18083, gateway.requests.first().url.port)
        assertEquals("/yieyu/v1/resolve", gateway.requests.first().url.encodedPath)
        assertEquals("c.wwwweb.top", gateway.requests.last().url.host)
    }
}
