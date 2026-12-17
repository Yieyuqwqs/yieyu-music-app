package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.RemoteApiSettings
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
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

/** 夜雨解析守卫：没填地址走内嵌原生（网易/酷我/酷狗），填了走自建 LX；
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
        accountStore = null,
        directResolver = null,
    )

    private val lxOk =
        """{"code":0,"data":"https://cdn.example.com/a.mp3","ext":{"qual":"320k","expi":3600}}"""
    // 网易云 enhance/player/url 真实响应形态
    private val neteaseOk =
        """{"data":[{"id":123,"url":"https://m8.music.126.net/a.mp3","br":320000,"size":123,"type":"mp3","expi":1200}],"code":200}"""
    // 酷我 anti.s response=url 真实响应形态
    private val kuwoOk =
        """{"code":200,"msg":"success","url":"https://er-sycdn.kuwo.cn/a.mp3"}"""

    @Test
    fun noAddress_embeddedNeteaseDirect(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, neteaseOk) }
        val resolved = client(FakeSettings(""), gateway)
            .resolve(MusicPlatform.NETEASE, "123", AudioQuality.HIGH)
        assertEquals("https://m8.music.126.net/a.mp3", resolved.url)
        assertEquals(AudioQuality.HIGH, resolved.quality)
        assertEquals(1, gateway.requests.size)
        assertEquals("music.163.com", gateway.requests[0].url.host)
        assertEquals("/api/song/enhance/player/url", gateway.requests[0].url.encodedPath)
        assertEquals("[123]", gateway.requests[0].url.queryParameter("ids"))
        assertEquals("320000", gateway.requests[0].url.queryParameter("br"))
        assertFalse(resolved.encrypted)
    }

    @Test
    fun oldDefaultAddressNotCustomized_embeddedNetease(): Unit = runBlocking {
        // 旧默认落盘但没显式保存：不落废网关，走内嵌
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, neteaseOk) }
        val resolved = client(FakeSettings("https://c.wwwweb.top", customized = false), gateway)
            .resolve(MusicPlatform.NETEASE, "123", AudioQuality.HIGH)
        assertEquals("https://m8.music.126.net/a.mp3", resolved.url)
        assertEquals("music.163.com", gateway.requests[0].url.host)
        assertEquals(1, gateway.requests.size)
    }

    @Test
    fun noAddress_embeddedKuwoDirect(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, kuwoOk) }
        val resolved = client(FakeSettings(""), gateway)
            .resolve(MusicPlatform.KUWO, "MUSIC_123", AudioQuality.HIGH)
        assertEquals("https://er-sycdn.kuwo.cn/a.mp3", resolved.url)
        assertEquals(1, gateway.requests.size)
        assertEquals("antiserver.kuwo.cn", gateway.requests[0].url.host)
        assertEquals("/anti.s", gateway.requests[0].url.encodedPath)
        assertEquals("convert_url3", gateway.requests[0].url.queryParameter("type"))
        assertEquals("123", gateway.requests[0].url.queryParameter("rid"))
        assertEquals("mp3", gateway.requests[0].url.queryParameter("format"))
        assertEquals("url", gateway.requests[0].url.queryParameter("response"))
    }

    @Test
    fun embeddedKuwo_flacFormatLadder(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ ->
            jsonResponse(request, """{"code":200,"url":"https://er-sycdn.kuwo.cn/a.flac"}""")
        }
        val resolved = client(FakeSettings(""), gateway)
            .resolve(MusicPlatform.KUWO, "123", AudioQuality.MASTER)
        assertEquals(AudioQuality.FLAC, resolved.quality)
        assertEquals("flac", gateway.requests[0].url.queryParameter("format"))
        assertEquals(1, gateway.requests.size)
    }

    @Test
    fun embeddedNetease_nullUrlLadderDown(): Unit = runBlocking {
        val gateway = RecordingGateway { request, attempt ->
            if (attempt == 1) {
                jsonResponse(request, """{"data":[{"id":123,"url":null,"br":999000}],"code":200}""")
            } else {
                jsonResponse(request, neteaseOk)
            }
        }
        val resolved = client(FakeSettings(""), gateway)
            .resolve(MusicPlatform.NETEASE, "123", AudioQuality.FLAC)
        assertEquals("https://m8.music.126.net/a.mp3", resolved.url)
        assertEquals(2, gateway.requests.size)
        assertEquals("999000", gateway.requests[0].url.queryParameter("br"))
        assertEquals("320000", gateway.requests[1].url.queryParameter("br"))
    }

    @Test
    fun embeddedUnsupportedPlatforms_explicitError(): Unit = runBlocking {
        for (platform in listOf(
            MusicPlatform.QQ, MusicPlatform.QISHUI,
            MusicPlatform.JOOX, MusicPlatform.BILIBILI, MusicPlatform.FANQIE,
        )) {
            val gateway = RecordingGateway { request, _ -> jsonResponse(request, lxOk) }
            val error = runCatching {
                client(FakeSettings(""), gateway).resolve(platform, "123", AudioQuality.HIGH)
            }.exceptionOrNull()
            assertTrue(error is SourceError)
            assertEquals(400, (error as SourceError).code)
            assertEquals(0, gateway.requests.size)
        }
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
            client(FakeSettings("http://127.0.0.1:1101", customized = true), gateway)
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
            FakeSettings("http://127.0.0.1:1101", customized = true), gateway,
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
            FakeSettings("http://127.0.0.1:1101", customized = true), gateway,
        ).resolve(MusicPlatform.NETEASE, "123", AudioQuality.FLAC)
        assertEquals("https://cdn.example.com/a.mp3", resolved.url)
        assertEquals(2, gateway.requests.size)
        assertEquals(gateway.requests[0].url, gateway.requests[1].url)
    }

    @Test
    fun transientDisconnectTwice_stopsLadder(): Unit = runBlocking {
        val gateway = RecordingGateway { _, _ -> throw SocketException("Connection reset") }
        try {
            client(FakeSettings("http://127.0.0.1:1101", customized = true), gateway)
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
            FakeSettings("http://127.0.0.1:1101", customized = true), gateway,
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
            client(FakeSettings("http://127.0.0.1:1101", customized = true), gateway)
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
            FakeSettings("http://127.0.0.1:1101", customized = true), gateway,
        ).resolve(MusicPlatform.KUWO, "123", AudioQuality.STANDARD)
        assertEquals("https://cdn.example.com/a.m4a", resolved.url)
        assertNull(resolved.ekey)
        assertFalse(resolved.encrypted)
    }

    @Test
    fun parseEmbedded_realShapes() {
        fun obj(text: String): JsonObject =
            Json.parseToJsonElement(text).jsonObject
        val netease = parseNeteaseEnhance(obj(neteaseOk), AudioQuality.FLAC)
        assertEquals("https://m8.music.126.net/a.mp3", netease?.url)
        assertEquals(AudioQuality.HIGH, netease?.quality)
        assertFalse(netease!!.encrypted)
        assertNull(parseNeteaseEnhance(
            obj("""{"data":[{"id":1,"url":null}],"code":200}"""), AudioQuality.HIGH,
        ))
        assertNull(parseNeteaseEnhance(obj("""{"data":[],"code":200}"""), AudioQuality.HIGH))
        val kuwo = parseKuwoAnti(obj(kuwoOk), AudioQuality.HIGH)
        assertEquals("https://er-sycdn.kuwo.cn/a.mp3", kuwo?.url)
        assertEquals(AudioQuality.HIGH, kuwo?.quality)
        assertNull(parseKuwoAnti(obj("""{"code":404,"msg":"no"}"""), AudioQuality.HIGH))
        assertEquals(999_000, neteaseBr(AudioQuality.MASTER))
        assertEquals(128_000, neteaseBr(AudioQuality.STANDARD))
        assertEquals("flac", kuwoFormat(AudioQuality.FLAC))
        assertEquals("mp3", kuwoFormat(AudioQuality.HIGH))
    }

    @Test
    fun firstTierSuccess_stopsImmediatelyOneRequest(): Unit = runBlocking {
        // 验收：首链成功立刻停，不打第二档、不回头请求别的平台
        val embedded = RecordingGateway { request, _ -> jsonResponse(request, neteaseOk) }
        client(FakeSettings(""), embedded)
            .resolve(MusicPlatform.NETEASE, "123", AudioQuality.MASTER)
        assertEquals(1, embedded.requests.size)
        val external = RecordingGateway { request, _ -> jsonResponse(request, lxOk) }
        client(FakeSettings("http://127.0.0.1:1101", customized = true), external)
            .resolve(MusicPlatform.KUGOU, "abcdef", AudioQuality.MASTER)
        assertEquals(1, external.requests.size)
        assertEquals("/api/v0/url/kg/abcdef/master", external.requests[0].url.encodedPath)
    }
}
