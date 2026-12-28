package com.yieyu.core.customsource

import java.io.IOException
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

/** 沙箱 HTTP 执行器（假拦截器应答，不联网）：响应限长、非 UTF-8 走 base64 兜底、默认 UA / 脚本 UA、
 * GET 不带 body、base64 请求体、网络错误包装成人话。 */
class SandboxExecutorTest {

    private class FakeServer(
        private val handler: (Request) -> Response,
    ) : Interceptor {
        var lastRequest: Request? = null
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            lastRequest = request
            return handler(request)
        }
    }

    private fun executor(
        server: FakeServer,
        allowCleartext: Boolean = false,
        allowPrivateNetwork: Boolean = false,
    ) = OkHttpSandboxExecutor(
        client = OkHttpClient.Builder().addInterceptor(server).build(),
        allowCleartext = { allowCleartext },
        allowPrivateNetwork = { allowPrivateNetwork },
    )

    private fun respond(request: Request, body: ByteArray, code: Int = 200): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Error")
            .header("X-From", "fake")
            .body(body.toResponseBody("application/octet-stream".toMediaType()))
            .build()

    @Test
    fun execute_returnsStatusHeadersAndText() = runBlocking {
        val server = FakeServer { respond(it, "{\"url\":\"https://cdn/x.mp3\"}".toByteArray()) }
        val response = executor(server).execute(SandboxRequest(url = "https://api.example.com/u"))
        assertEquals(200, response.statusCode)
        assertEquals("fake", response.headers["x-from"])
        assertTrue(response.bodyText.contains("cdn/x.mp3"))
        assertNull(response.bodyBase64)
        // 脚本没写 UA 时补浏览器 UA（很多平台接口按 UA 判客户端）
        assertTrue(server.lastRequest!!.header("User-Agent")!!.contains("Mozilla"))
    }

    @Test
    fun execute_scriptUserAgentKept() = runBlocking {
        val server = FakeServer { respond(it, "ok".toByteArray()) }
        executor(server).execute(
            SandboxRequest(
                url = "https://api.example.com/u",
                headers = mapOf("user-agent" to "MyScript/1.0"),
            ),
        )
        assertEquals("MyScript/1.0", server.lastRequest!!.header("User-Agent"))
    }

    @Test
    fun execute_nonUtf8BodyFallsBackToBase64() = runBlocking {
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x01)
        val server = FakeServer { respond(it, bytes) }
        val response = executor(server).execute(SandboxRequest(url = "https://api.example.com/bin"))
        assertEquals("", response.bodyText)
        assertEquals(
            java.util.Base64.getEncoder().encodeToString(bytes),
            response.bodyBase64,
        )
    }

    @Test
    fun execute_oversizedResponseAborted() = runBlocking {
        val big = ByteArray((SandboxLimits.MAX_RESPONSE_BYTES + 1).toInt()) { 'a'.code.toByte() }
        val server = FakeServer { respond(it, big) }
        try {
            executor(server).execute(SandboxRequest(url = "https://api.example.com/big"))
            fail("超限响应必须中断，不能整包读进内存")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("响应太大"))
        }
    }

    @Test
    fun execute_getDropsBodyAndPostSendsBase64Decoded() = runBlocking {
        val server = FakeServer { respond(it, "ok".toByteArray()) }
        executor(server).execute(
            SandboxRequest(url = "https://api.example.com/u", method = "GET", body = "ignored"),
        )
        assertNull(server.lastRequest!!.body)

        val payload = byteArrayOf(1, 2, 3, 4)
        executor(server).execute(
            SandboxRequest(
                url = "https://api.example.com/u",
                method = "POST",
                body = java.util.Base64.getEncoder().encodeToString(payload),
                bodyBase64 = true,
            ),
        )
        val sent = Buffer().also { server.lastRequest!!.body!!.writeTo(it) }.readByteArray()
        assertTrue(payload.contentEquals(sent))
    }

    @Test
    fun execute_badBase64BodyRejected() = runBlocking {
        val server = FakeServer { respond(it, "ok".toByteArray()) }
        try {
            executor(server).execute(
                SandboxRequest(
                    url = "https://api.example.com/u",
                    method = "POST",
                    body = "!!!not-base64!!!",
                    bodyBase64 = true,
                ),
            )
            fail("解不开的 base64 请求体应拒绝")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("base64"))
        }
    }

    @Test
    fun execute_networkErrorWrappedAndPolicyStillEnforced() = runBlocking {
        val server = FakeServer { throw IOException("connection reset") }
        try {
            executor(server).execute(SandboxRequest(url = "https://api.example.com/u"))
            fail("网络错误应包装成 CustomSourceException")
        } catch (e: CustomSourceException) {
            assertTrue(e.message!!.contains("脚本请求失败"))
        }
        // 本机网关：开了脚本局域网开关后 http 不开 ALLOW_HTTP 也能发
        val localServer = FakeServer { respond(it, "ok".toByteArray()) }
        val localResponse = executor(
            localServer, allowCleartext = false, allowPrivateNetwork = true,
        )
            .execute(SandboxRequest(url = "http://127.0.0.1:1101/api?id=1"))
        assertEquals(200, localResponse.statusCode)
        assertEquals("127.0.0.1", localServer.lastRequest!!.url.host)
        // 执行器入口同样过策略：公网明文未放行时根本不发请求
        val cleartextServer = FakeServer { respond(it, "ok".toByteArray()) }
        try {
            executor(cleartextServer, allowCleartext = false)
                .execute(SandboxRequest(url = "http://api.example.com/u"))
            fail("明文请求应被策略拦截")
        } catch (e: CustomSourceException) {
            assertNull(cleartextServer.lastRequest)
        }
    }
}
