package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 网络安全回归：元数据封禁的三层（字面异形/DNS 解析/重定向逐跳）、跨源重定向剥凭据头、取消真断连接、
 * 多脚本回退与音质梯子的边界。假拦截器应答，不联网。 */
class SandboxNetworkSecurityTest {

    private class FakeServer(
        private val handler: (Request) -> Response,
    ) : Interceptor {
        val requests = mutableListOf<Request>()
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            synchronized(requests) { requests += request }
            return handler(request)
        }
    }

    private fun executor(server: FakeServer, allowCleartext: Boolean = false) =
        OkHttpSandboxExecutor(
            client = OkHttpClient.Builder().addInterceptor(server).build(),
            allowCleartext = { allowCleartext },
        )

    private fun respond(
        request: Request,
        body: String = "ok",
        code: Int = 200,
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 300..399) "Redirect" else "OK")
            .body(body.toResponseBody("text/plain".toMediaType()))
        headers.forEach { (name, value) -> builder.header(name, value) }
        return builder.build()
    }

    private fun expectPolicyReject(url: String) {
        try {
            SandboxHttpPolicy.validate(SandboxRequest(url = url), allowCleartext = true)
            fail("应拒绝：$url")
        } catch (e: CustomSourceException) {
            // 预期
        }
    }

    @Test
    fun policy_metadataDisguisesBeyondPlainFormsRejected() {
        // 溢出截断形：元数据地址 + 2^32，会截断的解析器正好绕回被封地址
        expectPolicyReject("https://7147006462/latest/meta-data/")
        expectPolicyReject("https://99999999999999999999/latest/meta-data/")
        // 前导 0 带 9 的八/十进制歧义形
        expectPolicyReject("https://0169.254.169.254/latest/meta-data/")
        // NAT64 / 6to4 / IPv4 翻译内嵌元数据地址
        expectPolicyReject("https://[64:ff9b::a9fe:a9fe]/latest/meta-data/")
        expectPolicyReject("https://[64:ff9b::169.254.169.254]/latest/meta-data/")
        expectPolicyReject("https://[2002:a9fe:a9fe::]/latest/meta-data/")
        expectPolicyReject("https://[::ffff:0:a9fe:a9fe]/latest/meta-data/")
        // GCP 另一个元数据主机名 + EKS 任务元数据
        expectPolicyReject("https://metadata.google/computeMetadata/v1/")
        expectPolicyReject("https://169.254.170.23/v1/credentials")
    }

    @Test
    fun policy_resolvedAddressesCheckedAgainstBlocklist() {
        // 公网域名解析到元数据 IP（rebinding）：名字无害也要拦
        for (literal in listOf(
            "169.254.169.254", "100.100.100.200",
            "::ffff:a9fe:a9fe", "64:ff9b::a9fe:a9fe",
            "2002:a9fe:a9fe::", "fd00:ec2::254",
        )) {
            try {
                SandboxHttpPolicy.checkResolvedAddresses(
                    "evil.example.com",
                    listOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName(literal)),
                )
                fail("解析结果含 $literal 应整组拒绝")
            } catch (e: IOException) {
                // 预期
            }
        }
        // 公网解析结果放行
        SandboxHttpPolicy.checkResolvedAddresses(
            "api.example.com",
            listOf(InetAddress.getByName("8.8.8.8")),
        )
        // 域名解析到私网（rebinding 探内网）：默认整组拒绝，开开关才放行
        try {
            SandboxHttpPolicy.checkResolvedAddresses(
                "api.example.com",
                listOf(InetAddress.getByName("192.168.1.10")),
            )
            fail("解析到私网默认应拒绝")
        } catch (e: IOException) {
            // 预期
        }
        SandboxHttpPolicy.checkResolvedAddresses(
            "api.example.com",
            listOf(InetAddress.getByName("192.168.1.10")),
            allowPrivateNetwork = true,
        )
    }

    @Test
    fun policy_headersDedupedCaseInsensitiveAndLimited() {
        val checked = SandboxHttpPolicy.validate(
            SandboxRequest(
                url = "https://api.example.com/",
                headers = mapOf(
                    "content-type" to "text/plain",
                    "Content-Type" to "application/json",
                    "X-A" to "1",
                    "x-a" to "2",
                ),
            ),
            allowCleartext = false,
        )
        // 后写胜出且只剩一份：查到的 Content-Type 与实际发出的必须一致
        assertEquals(mapOf("Content-Type" to "application/json", "x-a" to "2"), checked.headers)

        val badHeaders = listOf(
            mapOf("Bad Name" to "1"),
            mapOf("X-Ok" to "a\r\nInjected: 1"),
            (1..101).associate { "X-H$it" to "1" },
            mapOf("X-Big" to "a".repeat(65 * 1024)),
        )
        for (headers in badHeaders) {
            try {
                SandboxHttpPolicy.validate(
                    SandboxRequest(url = "https://api.example.com/", headers = headers),
                    allowCleartext = false,
                )
                fail("应拒绝请求头：${headers.keys.first()}")
            } catch (e: CustomSourceException) {
                // 预期
            }
        }
        // URL 本身也有长度上限，头和 body 的限额不能被 query 绕开
        expectPolicyReject("https://api.example.com/?q=" + "a".repeat(33 * 1024))
    }

    @Test
    fun policy_returnedPlayUrlCannotPointAtMetadata() {
        assertEquals(
            "https://cdn.example.com/a.mp3",
            SandboxHttpPolicy.validateReturnedUrl("https://cdn.example.com/a.mp3"),
        )
        for (bad in listOf(
            "https://169.254.169.254/latest/meta-data/",
            "https://[::ffff:169.254.169.254]/a.mp3",
            "https://metadata.google.internal/a.mp3",
            "https://user:pass@cdn.example.com/a.mp3",
        )) {
            try {
                SandboxHttpPolicy.validateReturnedUrl(bad)
                fail("应拒绝返回直链：$bad")
            } catch (e: CustomSourceException) {
                // 预期
            }
        }
    }

    @Test
    fun execute_redirectToMetadataBlockedBeforeSecondRequest() = runBlocking {
        val server = FakeServer { request ->
            respond(request, code = 302, headers = mapOf("Location" to "https://169.254.169.254/latest/meta-data/"))
        }
        try {
            executor(server).execute(SandboxRequest(url = "https://api.example.com/start"))
            fail("重定向到元数据端点应被逐跳校验拦截")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("拒绝"))
        }
        // 第二跳根本没发出去（旧实现靠 network 拦截器，连接已建立才拒）
        assertEquals(1, server.requests.size)
    }

    @Test
    fun execute_crossOriginRedirectStripsCredentialsSameOriginKeeps() = runBlocking {
        val cross = FakeServer { request ->
            if (request.url.host == "api.example.com") {
                respond(request, code = 302, headers = mapOf("Location" to "https://cdn.example.com/final"))
            } else {
                respond(request)
            }
        }
        executor(cross).execute(
            SandboxRequest(
                url = "https://api.example.com/start",
                headers = mapOf(
                    "Cookie" to "session=script-own",
                    "Authorization" to "Bearer script-own",
                    "X-Keep" to "1",
                ),
            ),
        )
        val second = cross.requests[1]
        assertNull("跨源重定向不能带 Cookie", second.header("Cookie"))
        assertNull("跨源重定向不能带 Authorization", second.header("Authorization"))
        assertEquals("1", second.header("X-Keep"))

        val same = FakeServer { request ->
            if (request.url.encodedPath == "/start") {
                respond(request, code = 302, headers = mapOf("Location" to "/final"))
            } else {
                respond(request)
            }
        }
        executor(same).execute(
            SandboxRequest(
                url = "https://api.example.com/start",
                headers = mapOf("Cookie" to "session=script-own"),
            ),
        )
        assertEquals("session=script-own", same.requests[1].header("Cookie"))
    }

    @Test
    fun execute_redirectMethodRewriteAndLimit() = runBlocking {
        // 302 的 POST 降 GET 丢 body；307 保留方法与 body
        for ((code, expectMethod, expectBody) in listOf(
            Triple(302, "GET", ""),
            Triple(307, "POST", "payload"),
        )) {
            val server = FakeServer { request ->
                if (request.url.encodedPath == "/start") {
                    respond(request, code = code, headers = mapOf("Location" to "/final"))
                } else {
                    respond(request)
                }
            }
            executor(server).execute(
                SandboxRequest(
                    url = "https://api.example.com/start",
                    method = "POST",
                    headers = mapOf("Content-Type" to "text/plain"),
                    body = "payload",
                ),
            )
            val second = server.requests[1]
            assertEquals(expectMethod, second.method)
            val sentBody = second.body?.let { Buffer().also { b -> it.writeTo(b) }.readUtf8() }
            assertEquals(expectBody.ifEmpty { null }, sentBody)
            if (code == 302) assertNull(second.header("Content-Type"))
        }

        val loop = FakeServer { request ->
            respond(request, code = 302, headers = mapOf("Location" to "/loop"))
        }
        try {
            executor(loop).execute(SandboxRequest(url = "https://api.example.com/loop"))
            fail("无限重定向应被次数上限截断")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("重定向"))
        }
        assertEquals(21, loop.requests.size)
    }

    @Test
    fun execute_duplicateResponseHeadersCombinedNotOverwritten() = runBlocking {
        val server = FakeServer { request ->
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Set-Cookie", "a=1; Path=/")
                .addHeader("Set-Cookie", "b=2; Path=/")
                .header("X-Multi", "1")
                .addHeader("X-Multi", "2")
                .body("ok".toResponseBody("text/plain".toMediaType()))
                .build()
        }
        val response = executor(server).execute(SandboxRequest(url = "https://api.example.com/u"))
        assertEquals("a=1; Path=/\nb=2; Path=/", response.headers["set-cookie"])
        assertEquals("1, 2", response.headers["x-multi"])
    }

    @Test
    fun execute_cancellationCancelsUnderlyingCall() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val callCanceled = AtomicBoolean(false)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                callCanceled.set(chain.call().isCanceled())
                respond(chain.request())
            }
            .build()
        val http = OkHttpSandboxExecutor(client, allowCleartext = { false })
        val job = async(Dispatchers.Default) {
            http.execute(SandboxRequest(url = "https://api.example.com/slow"))
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        job.cancel()
        delay(100L)
        release.countDown()
        try {
            job.await()
            fail("取消后不应拿到响应")
        } catch (e: CancellationException) {
            // 预期
        }
        assertTrue("协程取消必须传导到 OkHttp Call", callCanceled.get())
    }
}

/** 解析层回退：多脚本顺序、失败汇总、音质梯子边界（真跑引擎 + mock 网络） */
class CustomSourceResolverFallbackTest {

    private class MockHttp(
        private val handler: (SandboxRequest) -> SandboxResponse,
    ) : SandboxHttpExecutor {
        override suspend fun execute(request: SandboxRequest): SandboxResponse =
            handler(SandboxHttpPolicy.validate(request, allowCleartext = false))
    }

    private val song = Song(
        id = "12345",
        title = "测试歌",
        artist = "测试歌手",
        durationMs = 200_000,
        source = MusicPlatform.NETEASE,
    )

    private fun scriptReturning(name: String, urlExpression: String, qualitys: String): String = """
        /** @name $name */
        lx.on('request', ({ info }) => Promise.resolve($urlExpression))
        lx.send('inited', { sources: { wy: {
          name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: $qualitys } } })
    """.trimIndent()

    @Test
    fun resolve_metadataPlayUrlRejectedAndFallsToNextScript() = runBlocking {
        val dir = Files.createTempDirectory("resolver-metadata").toFile()
        try {
            val http = MockHttp { SandboxResponse(200, "OK", emptyMap(), "{}") }
            val store = CustomSourceStore(dir, http)
            // 新导入排最前：先导入好源，再导入坏源，坏源先被尝试
            store.importScript(scriptReturning("好源", "'https://cdn.example.com/good.mp3'", "['128k']"))
            store.importScript(
                scriptReturning("坏源", "'https://169.254.169.254/latest/meta-data/'", "['128k']"),
            )
            val playUrl = CustomSourceResolver(store, http).resolve(song, AudioQuality.HIGH)!!
            assertEquals("https://cdn.example.com/good.mp3", playUrl.url)
            val bad = store.sources.value.first { it.meta.name == "坏源" }
            assertTrue(bad.lastError!!.contains("拒绝"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resolve_publicHttpKeptAsIsGold() = runBlocking {
        val dir = Files.createTempDirectory("resolver-http-upgrade").toFile()
        try {
            val http = MockHttp { SandboxResponse(200, "OK", emptyMap(), "{}") }
            val store = CustomSourceStore(dir, http)
            // 金标：脚本只收 URL 原样交播放器，不升 https
            store.importScript(
                scriptReturning(
                    "明文源",
                    "'http://m8.music.126.net/abc/song.mp3'",
                    "['128k']",
                ),
            )
            val playUrl = CustomSourceResolver(store, http).resolve(song, AudioQuality.HIGH)!!
            assertEquals("http://m8.music.126.net/abc/song.mp3", playUrl.url)
            assertNull(playUrl.fallbackUrl)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resolve_localHttpKeptWithoutFallback() = runBlocking {
        val dir = Files.createTempDirectory("resolver-local-http").toFile()
        try {
            val http = MockHttp { SandboxResponse(200, "OK", emptyMap(), "{}") }
            val store = CustomSourceStore(dir, http)
            store.importScript(
                scriptReturning(
                    "本地源",
                    "'http://192.168.1.10:1101/song.mp3'",
                    "['128k']",
                ),
            )
            val playUrl = CustomSourceResolver(store, http).resolve(song, AudioQuality.HIGH)!!
            assertEquals("http://192.168.1.10:1101/song.mp3", playUrl.url)
            assertNull(playUrl.fallbackUrl)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resolve_httpsKeptWithoutFallback() = runBlocking {
        val dir = Files.createTempDirectory("resolver-https").toFile()
        try {
            val http = MockHttp { SandboxResponse(200, "OK", emptyMap(), "{}") }
            val store = CustomSourceStore(dir, http)
            store.importScript(
                scriptReturning(
                    "加密源",
                    "'https://cdn.example.com/song.mp3'",
                    "['128k']",
                ),
            )
            val playUrl = CustomSourceResolver(store, http).resolve(song, AudioQuality.HIGH)!!
            assertEquals("https://cdn.example.com/song.mp3", playUrl.url)
            assertNull(playUrl.fallbackUrl)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resolve_unrecognizedDeclaredQualityAttemptsVerbatimWord() = runBlocking {
        val dir = Files.createTempDirectory("resolver-quality").toFile()
        try {
            val http = MockHttp { SandboxResponse(200, "OK", emptyMap(), "{}") }
            val store = CustomSourceStore(dir, http)
            store.importScript(
                scriptReturning("怪音质源", "'https://cdn.example.com/' + info.type + '.mp3'", "['999k']"),
            )
            val playUrl = CustomSourceResolver(store, http).resolve(song, AudioQuality.HIGH)!!
            // 自有词原样派发，不换宿主造的 320k；回报音质按请求档兜底
            assertEquals("https://cdn.example.com/999k.mp3", playUrl.url)
            assertEquals(AudioQuality.HIGH, playUrl.quality)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resolve_duplicatePlatformCodeUsesMusicUrlDeclaration() = runBlocking {
        val dir = Files.createTempDirectory("resolver-duplicate").toFile()
        try {
            val http = MockHttp { SandboxResponse(200, "OK", emptyMap(), "{}") }
            val store = CustomSourceStore(dir, http)
            store.importScript(
                """
                /** @name 双声明源 */
                lx.on('request', ({ info }) =>
                  Promise.resolve('https://cdn.example.com/' + info.type + '.mp3'))
                lx.send('inited', { sources: {
                  WY: { name: 'wy', type: 'music', actions: ['lyric'], qualitys: ['128k'] },
                  wy: { name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['flac'] },
                } })
                """.trimIndent(),
            )
            val playUrl = CustomSourceResolver(store, http).resolve(song, AudioQuality.FLAC)!!
            assertEquals("https://cdn.example.com/flac.mp3", playUrl.url)
            assertEquals(AudioQuality.FLAC, playUrl.quality)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resolve_initFailureDoesNotRetryEveryQuality() = runBlocking {
        val dir = Files.createTempDirectory("resolver-init").toFile()
        try {
            val configRequests = AtomicInteger(0)
            val http = MockHttp { request ->
                if (request.url.contains("config") && configRequests.incrementAndGet() > 1) {
                    throw CustomSourceException("config down")
                }
                SandboxResponse(200, "OK", emptyMap(), "{}")
            }
            val store = CustomSourceStore(dir, http)
            store.importScript(scriptReturning("好源", "'https://cdn.example.com/good.mp3'", "['128k']"))
            // 坏源靠请求拿配置才注册 handler+声明；探活时配置通、解析时配置挂。解析探活不判死的前提是
            // handler 已注册——这里 handler 也没注册，初始化真失败，且不该逐档重试。
            store.importScript(
                """
                /** @name 配置源 */
                lx.request('https://api.example.com/config', (err, resp) => {
                  if (err) return
                  lx.on('request', () => Promise.resolve('https://cdn.example.com/bad.mp3'))
                  lx.send('inited', { sources: { wy: {
                    name: 'wy', type: 'music', actions: ['musicUrl'],
                    qualitys: ['128k', '320k', 'flac'] } } })
                })
                """.trimIndent(),
            )
            val playUrl = CustomSourceResolver(store, http).resolve(song, AudioQuality.FLAC)!!
            assertEquals("https://cdn.example.com/good.mp3", playUrl.url)
            // 探活 1 次 + 解析初始化 1 次；降档重试会让这里变成 4
            assertEquals(2, configRequests.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resolve_allScriptsFailAggregatesReasons() = runBlocking {
        val dir = Files.createTempDirectory("resolver-aggregate").toFile()
        try {
            val http = MockHttp { SandboxResponse(200, "OK", emptyMap(), "{}") }
            val store = CustomSourceStore(dir, http)
            fun rejecting(name: String, reason: String) = """
                /** @name $name */
                lx.on('request', () => Promise.reject(new Error('$reason')))
                lx.send('inited', { sources: { wy: {
                  name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
            """.trimIndent()
            store.importScript(rejecting("甲源", "甲源没资源"))
            store.importScript(rejecting("乙源", "乙源没资源"))
            try {
                CustomSourceResolver(store, http).resolve(song, AudioQuality.HIGH)
                fail("全部脚本失败应抛汇总错误")
            } catch (e: CustomSourceException) {
                assertTrue(e.message!!.contains("甲源没资源"))
                assertTrue(e.message!!.contains("乙源没资源"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun validate_responseLimitClampedToImportCap() {
        // 宿主下载脚本可放宽到导入上限，脚本无从放大到天文数字
        val widened = SandboxHttpPolicy.validate(
            SandboxRequest(
                url = "https://api.example.com/x.js",
                maxResponseBytes = SandboxLimits.MAX_IMPORTED_BYTES.toLong(),
            ),
            allowCleartext = false,
        )
        assertEquals(SandboxLimits.MAX_IMPORTED_BYTES.toLong(), widened.maxResponseBytes)
        val absurd = SandboxHttpPolicy.validate(
            SandboxRequest(url = "https://api.example.com/", maxResponseBytes = Long.MAX_VALUE),
            allowCleartext = false,
        )
        assertEquals(SandboxLimits.MAX_IMPORTED_BYTES.toLong(), absurd.maxResponseBytes)
        val default = SandboxHttpPolicy.validate(
            SandboxRequest(url = "https://api.example.com/"),
            allowCleartext = false,
        )
        assertEquals(SandboxLimits.MAX_RESPONSE_BYTES, default.maxResponseBytes)
    }
}
