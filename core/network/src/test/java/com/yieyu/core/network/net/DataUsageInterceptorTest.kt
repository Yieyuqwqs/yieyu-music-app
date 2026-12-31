package com.yieyu.core.network.net

import java.net.Proxy
import java.net.ProxySelector
import javax.net.SocketFactory
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import okhttp3.Authenticator
import okhttp3.Cache
import okhttp3.CertificatePinner
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.EventListener

import com.yieyu.core.domain.model.DataCategory
import com.yieyu.core.domain.model.DataUsageSnapshot
import com.yieyu.core.domain.repository.DataUsageRepository
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test

/** 流量计量拦截器：标记优先于域名归类、请求/响应字节都记、读完或关闭时上报、计量层抛异常绝不影响请求本身。 */
class DataUsageInterceptorTest {

    private class RecordingRepository(
        private val failOnRecord: Boolean = false,
    ) : DataUsageRepository {
        val records = mutableListOf<Triple<String, DataCategory, Long>>()
        override val snapshot: StateFlow<DataUsageSnapshot> =
            MutableStateFlow(DataUsageSnapshot())
        override fun record(
            platformKey: String,
            category: DataCategory,
            bytes: Long,
            metered: Boolean?,
            savedBytesEstimate: Long,
        ) {
            if (failOnRecord) throw IllegalStateException("计量层坏了")
            records += Triple(platformKey, category, bytes)
        }
        override fun clear() = Unit
        override fun replaceSnapshot(snapshot: DataUsageSnapshot) = Unit
    }

    private class FakeChain(
        private val request: Request,
        private val responseBody: String?,
    ) : Interceptor.Chain {
        override fun request(): Request = request
        override fun proceed(request: Request): Response {
            val builder = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
            if (responseBody != null) {
                builder.body(responseBody.toResponseBody("text/plain".toMediaType()))
            }
            return builder.build()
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

    @Test
    fun responseBytes_countedByHostClassification() {
        val repository = RecordingRepository()
        val request = Request.Builder().url("https://music.163.com/api/song").build()
        val response = DataUsageInterceptor(repository)
            .intercept(FakeChain(request, "hello"))
        // 边读边数：没读完不上报，读到 EOF 一次上报全部
        assertEquals(emptyList<Triple<String, DataCategory, Long>>(), repository.records)
        assertEquals("hello", response.body!!.string())
        assertEquals(
            listOf(Triple("netease", DataCategory.API, 5L)),
            repository.records,
        )
    }

    @Test
    fun tag_overridesHostClassification() {
        val repository = RecordingRepository()
        val request = Request.Builder()
            .url("https://cdn.unknown.example.com/file.mp3")
            .tag(DataUsageTag::class.java, DataUsageTag("qq", DataCategory.DOWNLOAD))
            .build()
        val response = DataUsageInterceptor(repository)
            .intercept(FakeChain(request, "abcd"))
        response.body!!.string()
        assertEquals(
            listOf(Triple("qq", DataCategory.DOWNLOAD, 4L)),
            repository.records,
        )
    }

    @Test
    fun requestBytes_recordedUpFront() {
        val repository = RecordingRepository()
        val request = Request.Builder()
            .url("https://api.kugou.com/search")
            .post("{\"q\":\"歌\"}".toRequestBody("application/json".toMediaType()))
            .build()
        DataUsageInterceptor(repository).intercept(FakeChain(request, null))
        // 请求体按已知长度先记一笔（UTF-8 字节数），无响应体不报错
        assertEquals(
            listOf(Triple("kugou", DataCategory.API, 11L)),
            repository.records,
        )
    }

    @Test
    fun closeWithoutFullRead_flushesCountedBytes() {
        val repository = RecordingRepository()
        val request = Request.Builder().url("https://www.kuwo.cn/api").build()
        val response = DataUsageInterceptor(repository)
            .intercept(FakeChain(request, "0123456789"))
        val source = response.body!!.source()
        val buffer = okio.Buffer()
        source.read(buffer, 4L)
        source.close()
        // 计量口径是「线上已流过的字节」：缓冲层一次拉满，应用只消费 4 字节
        // 也已实际下载了全部 10 字节，关闭时如实上报
        assertEquals(
            listOf(Triple("kuwo", DataCategory.API, 10L)),
            repository.records,
        )
    }

    @Test
    fun repositoryFailure_neverBreaksRequest() {
        val repository = RecordingRepository(failOnRecord = true)
        val request = Request.Builder()
            .url("https://music.163.com/api")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        val response = DataUsageInterceptor(repository)
            .intercept(FakeChain(request, "ok"))
        // 计量失败被吞，响应照常可读
        assertEquals("ok", response.body!!.string())
    }
}
