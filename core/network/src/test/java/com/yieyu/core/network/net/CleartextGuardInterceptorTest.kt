package com.yieyu.core.network.net

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.net.Proxy
import java.net.ProxySelector
import javax.net.SocketFactory
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import okhttp3.Authenticator
import okhttp3.Cache
import okhttp3.Call
import okhttp3.CertificatePinner
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/** 明文守卫拦截器接进真实请求链后的行为：首跳打原始主机标记、跨 host 重定向摘掉密钥头与 ?key=、
 * 带 body 跨 host 直接拒绝、http 默认拦截不进链。 */
class CleartextGuardInterceptorTest {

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
                .body("".toResponseBody("text/plain".toMediaType()))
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
        override fun withDns(dns: Dns): Interceptor.Chain = this
        override fun withSocketFactory(socketFactory: SocketFactory): Interceptor.Chain = this
        override fun withRetryOnConnectionFailure(retryOnConnectionFailure: Boolean): Interceptor.Chain = this
        override fun withAuthenticator(authenticator: Authenticator): Interceptor.Chain = this
        override fun withCookieJar(cookieJar: CookieJar): Interceptor.Chain = this
        override fun withCache(cache: Cache?): Interceptor.Chain = this
        override fun withProxy(proxy: Proxy?): Interceptor.Chain = this
        override fun withProxySelector(proxySelector: ProxySelector): Interceptor.Chain = this
        override fun withProxyAuthenticator(proxyAuthenticator: Authenticator): Interceptor.Chain = this
        override fun withSslSocketFactory(sslSocketFactory: SSLSocketFactory?, x509TrustManager: X509TrustManager?): Interceptor.Chain = this
        override fun withHostnameVerifier(hostnameVerifier: HostnameVerifier): Interceptor.Chain = this
        override fun withCertificatePinner(certificatePinner: CertificatePinner): Interceptor.Chain = this
        override fun withConnectionPool(connectionPool: ConnectionPool): Interceptor.Chain = this
        override val followSslRedirects: Boolean = true
        override val followRedirects: Boolean = true
        override val dns: Dns = Dns.SYSTEM
        override val socketFactory: SocketFactory = SocketFactory.getDefault()
        override val retryOnConnectionFailure: Boolean = true
        override val authenticator: Authenticator = Authenticator.NONE
        override val cookieJar: CookieJar = CookieJar.NO_COOKIES
        override val cache: Cache? = null
        override val proxy: Proxy? = null
        override val proxySelector: ProxySelector = ProxySelector.getDefault()
        override val proxyAuthenticator: Authenticator = Authenticator.NONE
        override val sslSocketFactoryOrNull: SSLSocketFactory? = null
        override val x509TrustManagerOrNull: X509TrustManager? = null
        override val hostnameVerifier: HostnameVerifier = HostnameVerifier { _, _ -> true }
        override val certificatePinner: CertificatePinner = CertificatePinner.DEFAULT
        override val connectionPool: ConnectionPool = ConnectionPool()
        override val eventListener: EventListener = EventListener.NONE
    }

    private fun request(url: String, configure: Request.Builder.() -> Unit = {}): Request =
        Request.Builder().url(url).apply(configure).build()

    @Test
    fun firstHop_tagsOriginalHostAndKeepsKey() {
        val chain = FakeChain(
            request("https://gateway.example.com/api?key=secret") {
                header("X-Request-Key", "secret")
            },
        )
        CleartextGuardInterceptor(allowCleartext = { false }).intercept(chain)
        val proceeded = chain.proceeded!!
        assertEquals(
            "gateway.example.com",
            proceeded.tag(OriginalHostTag::class.java)?.host,
        )
        assertEquals("secret", proceeded.header("X-Request-Key"))
        assertEquals("secret", proceeded.url.queryParameter("key"))
    }

    @Test
    fun sameHostRedirect_keepsKey() {
        val chain = FakeChain(
            request("https://gateway.example.com/other?key=secret") {
                header("X-Request-Key", "secret")
                tag(OriginalHostTag::class.java, OriginalHostTag("gateway.example.com"))
            },
        )
        CleartextGuardInterceptor(allowCleartext = { false }).intercept(chain)
        assertEquals("secret", chain.proceeded!!.header("X-Request-Key"))
        assertEquals("secret", chain.proceeded!!.url.queryParameter("key"))
    }

    @Test
    fun crossHostRedirect_stripsKeyHeaderAndQuery() {
        val chain = FakeChain(
            request("https://cdn.other.example.com/song.mp3?key=secret&keep=1") {
                header("X-Request-Key", "secret")
                header("X-Custom-Key", "secret2")
                header("X-Keep", "yes")
                tag(OriginalHostTag::class.java, OriginalHostTag("gateway.example.com"))
            },
        )
        CleartextGuardInterceptor(
            allowCleartext = { false },
            keyHeader = { "X-Custom-Key" },
        ).intercept(chain)
        val proceeded = chain.proceeded!!
        // 网关密钥绝不能跟着重定向去另一台主机；无关头与参数保留
        assertNull(proceeded.header("X-Request-Key"))
        assertNull(proceeded.header("X-Custom-Key"))
        assertEquals("yes", proceeded.header("X-Keep"))
        assertNull(proceeded.url.queryParameter("key"))
        assertEquals("1", proceeded.url.queryParameter("keep"))
    }

    @Test
    fun crossHostRedirectWithBody_rejected() {
        val chain = FakeChain(
            request("https://other.example.com/submit") {
                post("{}".toRequestBody("application/json".toMediaType()))
                tag(OriginalHostTag::class.java, OriginalHostTag("gateway.example.com"))
            },
        )
        try {
            CleartextGuardInterceptor(allowCleartext = { true }).intercept(chain)
            fail("带 body 跨 host 必须拒绝")
        } catch (e: IOException) {
            assertNotNull(e.message)
        }
        assertNull("拒绝时不能进链", chain.proceeded)
    }

    @Test
    fun http_blockedByDefaultAndAllowedWhenOptedIn() {
        val blocked = FakeChain(request("http://gateway.example.com/api"))
        try {
            CleartextGuardInterceptor(allowCleartext = { false }).intercept(blocked)
            fail("默认应拦截明文 http")
        } catch (e: IOException) {
            assertEquals(true, e.message!!.contains("允许明文 http"))
        }
        assertNull(blocked.proceeded)

        val allowed = FakeChain(request("http://192.168.1.10:1101/api"))
        CleartextGuardInterceptor(allowCleartext = { true }).intercept(allowed)
        assertNotNull(allowed.proceeded)
    }

    @Test
    fun localHttp_allowedWithoutOptIn() {
        // 本地网关确切形态：开关关着也放行，且密钥头原样保留
        for (url in listOf(
            "http://127.0.0.1:1101/api/v0/",
            "http://localhost:1101/api/v0/url/wy/1/320k",
            "http://192.168.1.10:1101/api/v0/",
        )) {
            val chain = FakeChain(request(url) { header("X-Request-Key", "secret") })
            CleartextGuardInterceptor(allowCleartext = { false }).intercept(chain)
            assertNotNull("$url 应放行", chain.proceeded)
            assertEquals("secret", chain.proceeded!!.header("X-Request-Key"))
        }
    }

    @Test
    fun builtInGateway_exactEndpointAllowedOtherPortBlocked() {
        val allowed = FakeChain(
            request("http://47.93.170.110:18083/yieyu/v1/resolve") {
                header("X-Request-Key", "public-token")
            },
        )
        CleartextGuardInterceptor(allowCleartext = { false }).intercept(allowed)
        assertNotNull(allowed.proceeded)
        assertEquals("public-token", allowed.proceeded!!.header("X-Request-Key"))

        val blocked = FakeChain(request("http://47.93.170.110:8081/api/v0/url/wy/1/128k"))
        try {
            CleartextGuardInterceptor(allowCleartext = { false }).intercept(blocked)
            fail("内置网关例外不能扩到其他端口")
        } catch (e: IOException) {
            // 预期
        }
        assertNull(blocked.proceeded)
    }

    @Test
    fun localToPublicHttpRedirect_blockedAndKeyNotSent() {
        // 本地网关 302 到公网 http：开关没开必须拦，密钥不能跟过去
        val chain = FakeChain(
            request("http://cdn.example.com/song.mp3?key=secret") {
                header("X-Request-Key", "secret")
                tag(OriginalHostTag::class.java, OriginalHostTag("127.0.0.1"))
            },
        )
        try {
            CleartextGuardInterceptor(allowCleartext = { false }).intercept(chain)
            fail("本地→公网 http 重定向必须拦截")
        } catch (e: IOException) {
            // 预期
        }
        assertNull(chain.proceeded)
    }

    @Test
    fun httpsDowngradeRedirect_blockedAtNetworkLayer() {
        // https 首跳放行、重定向降级到 http 的第二跳必须被拦（拦截器挂 network 层）
        val chain = FakeChain(
            request("http://cdn.example.com/song.mp3") {
                tag(OriginalHostTag::class.java, OriginalHostTag("gateway.example.com"))
            },
        )
        try {
            CleartextGuardInterceptor(allowCleartext = { false }).intercept(chain)
            fail("降级重定向必须拦截")
        } catch (e: IOException) {
            // 预期
        }
        assertNull(chain.proceeded)
    }
}
