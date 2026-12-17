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
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 旧版网关口径回归守卫：无闸门（无串行锁/最小间隔/冷却）、探测不堵默认（公网 IKUN 直发、本地 LX 直发、
 * 形态失败才探一轮）、限流如实上抛不连环重试、瞬时断连同档只重试一次、远程配置不覆盖用户 URL/KEY。 */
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
        val bodies = CopyOnWriteArrayList<String>()
        private val counter = AtomicInteger(0)

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests += request
            bodies += request.body?.let { body ->
                Buffer().also { body.writeTo(it) }.readUtf8()
            }.orEmpty()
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
        remoteBase: String? = null,
        remoteKey: String? = null,
    ): ResolveClient = ResolveClient(
        client = OkHttpClient.Builder().addInterceptor(gateway).build(),
        json = Json { ignoreUnknownKeys = true },
        settings = settings,
        remoteBaseUrlOverride = { remoteBase },
        remoteApiKeyOverride = { remoteKey },
    )

    private val ikunOk =
        """{"code":200,"url":"https://cdn.example.com/a.mp3","quality":"320k","message":"ok"}"""
    private val lxOk =
        """{"code":0,"data":"https://cdn.example.com/a.mp3","ext":{"qual":"320k","expi":3600}}"""

    @Test
    fun publicDefault_ikunDirectNoProbe(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, ikunOk) }
        val resolved = client(FakeSettings("https://c.wwwweb.top"), gateway)
            .resolve(MusicPlatform.NETEASE, "123", AudioQuality.HIGH)
        assertEquals("https://cdn.example.com/a.mp3", resolved.url)
        // 直发正式请求一次：没有探测请求挡在前面
        assertEquals(1, gateway.requests.size)
        assertEquals("POST", gateway.requests[0].method)
        assertEquals("/app/getUrl", gateway.requests[0].url.encodedPath)
    }

    @Test
    fun localGateway_lxDirectNoProbe_remoteDoesNotOverrideUser(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, lxOk) }
        val resolved = client(
            FakeSettings("http://127.0.0.1:1101", key = "user-key", customized = true),
            gateway,
            remoteBase = "https://remote.example",
            remoteKey = "remote-key",
        ).resolve(MusicPlatform.NETEASE, "123", AudioQuality.HIGH)
        assertEquals("https://cdn.example.com/a.mp3", resolved.url)
        assertEquals(1, gateway.requests.size)
        val request = gateway.requests[0]
        assertEquals("GET", request.method)
        assertEquals("127.0.0.1", request.url.host)
        assertEquals("/api/v0/url/wy/123/320k", request.url.encodedPath)
        // 用户 KEY 原样发，远程 KEY 不覆盖
        assertEquals("user-key", request.header("X-Request-Key"))
    }

    @Test
    fun localGateway_relativeProxyData_resolvedAgainstBase(): Unit = runBlocking {
        // 网关全 200 却逐档被拒的真机形态：data 是相对代理路径，
        // 必须按网关地址解析成绝对直链，一档成功不再打完整条梯子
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
    fun qishuiEncrypted_ladderWalksAllTiersFallback(): Unit = runBlocking {
        // 金标原样：加密档存兜底继续降档找明文，全程加密才交兜底
        val gateway = RecordingGateway { request, _ ->
            jsonResponse(
                request,
                """{"code":200,"url":"https://cdn.example.com/a.m4a","ekey":"abc","quality":"flac"}""",
            )
        }
        val resolved = client(FakeSettings("https://c.wwwweb.top"), gateway)
            .resolve(MusicPlatform.QISHUI, "123", AudioQuality.MASTER)
        assertTrue(resolved.encrypted)
        assertEquals(5, gateway.requests.size)
    }

    @Test
    fun keyOnlyCustomized_remoteDoesNotOverrideUrlOrKey(): Unit = runBlocking {
        // 只改了 KEY 没改地址：RemoteApiSettingsImpl 现在报 customized=true
        val gateway = RecordingGateway { request, _ -> jsonResponse(request, ikunOk) }
        client(
            FakeSettings("https://c.wwwweb.top", key = "user-key", customized = true),
            gateway,
            remoteBase = "https://remote.example",
            remoteKey = "remote-key",
        ).resolve(MusicPlatform.NETEASE, "123", AudioQuality.HIGH)
        // 直发 getUrl 取链（checkAuth 硬门禁已拆：明文校验无实证、真机证伪），请求带用户 KEY
        assertEquals(1, gateway.requests.size)
        assertEquals("/app/getUrl", gateway.requests[0].url.encodedPath)
        assertEquals("POST", gateway.requests[0].method)
        assertEquals("c.wwwweb.top", gateway.requests[0].url.host)
        assertTrue(gateway.bodies.all { it.contains("user-key") })
        assertTrue(gateway.bodies.none { it.contains("remote-key") })
    }

    @Test
    fun shapeMismatch_probesOnceThenRetriesWithDetectedKind(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ ->
            when {
                // 公网乐观直发 IKUN，服务端其实是 LX：正式请求与 IKUN 探针都回 LX 信封
                request.method == "POST" ->
                    jsonResponse(request, """{"code":0,"data":"https://cdn.example.com/a.mp3"}""")
                // LX 源清单探针
                request.url.encodedPath == "/api/v0/" ->
                    jsonResponse(request, """{"code":0,"source":{"wy":{}}}""")
                else -> jsonResponse(request, lxOk)
            }
        }
        val resolved = client(FakeSettings("https://gateway.example.com"), gateway)
            .resolve(MusicPlatform.NETEASE, "123", AudioQuality.HIGH)
        assertEquals("https://cdn.example.com/a.mp3", resolved.url)
        // 正式直发 1 + 一轮探测（IKUN 探针+LX 探针）+ 新类型正式请求 1，不多打
        assertEquals(4, gateway.requests.size)
        assertEquals("/api/v0/url/wy/123/320k", gateway.requests[3].url.encodedPath)
    }

    @Test
    fun rateLimited_throwsImmediatelyNoRetryNoLadderNoCooldown(): Unit = runBlocking {
        val gateway = RecordingGateway { request, _ ->
            jsonResponse(request, """{"code":429,"message":"请求过于频繁，请稍后再试"}""")
        }
        val resolveClient = client(FakeSettings("https://c.wwwweb.top"), gateway)
        repeat(2) {
            try {
                // FLAC 梯子有五档：限流必须第一档就停，不降档连环打
                resolveClient.resolve(MusicPlatform.NETEASE, "123", AudioQuality.FLAC)
                fail("限流应如实上抛")
            } catch (e: SourceError) {
                assertEquals(429, e.code)
                assertTrue(e.isRateLimited)
            }
        }
        // 两次调用各打一次：无退避重试、无冷却期拦截第二次
        assertEquals(2, gateway.requests.size)
    }

    @Test
    fun transientDisconnect_retriesSameTierOnceThenSucceeds(): Unit = runBlocking {
        val gateway = RecordingGateway { request, attempt ->
            if (attempt == 1) throw SocketException("Connection reset")
            jsonResponse(request, ikunOk)
        }
        val resolved = client(FakeSettings("https://c.wwwweb.top"), gateway)
            .resolve(MusicPlatform.NETEASE, "123", AudioQuality.FLAC)
        assertEquals("https://cdn.example.com/a.mp3", resolved.url)
        assertEquals(2, gateway.requests.size)
        // 同档同请求重试（body 一致），不是降档
        assertEquals(gateway.bodies[0], gateway.bodies[1])
    }

    @Test
    fun transientDisconnectTwice_stopsLadder(): Unit = runBlocking {
        val gateway = RecordingGateway { _, _ -> throw SocketException("Connection reset") }
        try {
            client(FakeSettings("https://c.wwwweb.top"), gateway)
                .resolve(MusicPlatform.NETEASE, "123", AudioQuality.FLAC)
            fail("瞬时断连重试一次仍失败应上抛")
        } catch (e: SourceError) {
            assertEquals(503, e.code)
        }
        // 首档 + 同档重试一次 = 2，之后停梯子，不逐档连环打
        assertEquals(2, gateway.requests.size)
    }

    @Test
    fun concurrentResolves_notSerializedByGatewayMutex(): Unit = runBlocking {
        val entered = CountDownLatch(2)
        val bothInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
        val gateway = RecordingGateway { request, _ ->
            entered.countDown()
            // 两请求必须能同时在飞：有串行锁时第二个进不来，这里等到超时
            if (entered.await(2, TimeUnit.SECONDS)) bothInFlight.set(true)
            jsonResponse(request, ikunOk)
        }
        val resolveClient = client(FakeSettings("https://c.wwwweb.top"), gateway)
        val first = async(Dispatchers.Default) {
            resolveClient.resolve(MusicPlatform.NETEASE, "123", AudioQuality.HIGH)
        }
        val second = async(Dispatchers.Default) {
            resolveClient.resolve(MusicPlatform.NETEASE, "456", AudioQuality.HIGH)
        }
        assertEquals("https://cdn.example.com/a.mp3", first.await().url)
        assertEquals("https://cdn.example.com/a.mp3", second.await().url)
        assertEquals(2, gateway.requests.size)
        assertTrue("网关请求被串行锁堵住", bothInFlight.get())
    }

    @Test
    fun ikunEkey_carriedVerbatimNotNormalized(): Unit = runBlocking {
        // ekey 原样填入：不 trim、不解析结构、不按平台分支；
        // 加密判定沿用 hasEkey 旧口径，排序仍只作兜底
        val gateway = RecordingGateway { request, _ ->
            jsonResponse(
                request,
                """{"code":200,"url":"https://cdn.example.com/a.m4a","ekey":" abc+def ","quality":"128k"}""",
            )
        }
        val resolved = client(FakeSettings("https://c.wwwweb.top"), gateway)
            .resolve(MusicPlatform.NETEASE, "123", AudioQuality.STANDARD)
        assertEquals(" abc+def ", resolved.ekey)
        assertTrue(resolved.encrypted)
    }

    @Test
    fun ikunEkey_wrongTypeIgnoredUrlStillSucceeds(): Unit = runBlocking {
        for (ekeyJson in listOf("123", "null", "false", "\"\"")) {
            val gateway = RecordingGateway { request, _ ->
                jsonResponse(
                    request,
                    """{"code":200,"url":"https://cdn.example.com/a.mp3","ekey":$ekeyJson,"quality":"128k"}""",
                )
            }
            val resolved = client(FakeSettings("https://c.wwwweb.top"), gateway)
                .resolve(MusicPlatform.NETEASE, "123", AudioQuality.STANDARD)
            assertEquals("https://cdn.example.com/a.mp3", resolved.url)
            assertFalse(resolved.encrypted)
            // 空串是字符串类型：原样保留；非字符串一律忽略成 null
            assertEquals(if (ekeyJson == "\"\"") "" else null, resolved.ekey)
        }
        assertNull(
            client(FakeSettings("https://c.wwwweb.top"), RecordingGateway { request, _ ->
                jsonResponse(request, ikunOk)
            }).resolve(MusicPlatform.NETEASE, "123", AudioQuality.HIGH).ekey,
        )
    }

    @Test
    fun lxGateway_cardKeySentAsKeyHeaderAndQuery(): Unit = runBlocking {
        // lx-source-next 协议：GET /api/v0/url/{wy}/{id}/{quality}，卡密走
        // X-Request-Key 头或 ?key= 二选一。用户只填网关卡密框（API_KEY 空）
        // 时 LX 通道必须认卡密，与 IKUN authst 同口径。
        val headerGateway = RecordingGateway { request, _ -> jsonResponse(request, lxOk) }
        client(
            FakeSettings("http://127.0.0.1:1101", customized = true, cardKey = "card-1"),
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
        // lx-source-next 出错时 data 是错误音频：哪怕 code 报成功也绝不交播放器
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
        ).resolve(MusicPlatform.QQ, "mid123", AudioQuality.STANDARD)
        // 金标：LX 首档直交，encrypted 写死 false，不认 ekey
        assertEquals("https://cdn.example.com/a.m4a", resolved.url)
        assertNull(resolved.ekey)
        assertFalse(resolved.encrypted)
    }
}
