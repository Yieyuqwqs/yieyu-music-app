package com.yieyu.core.network.net

import com.yieyu.core.domain.model.DataCategory
import com.yieyu.core.domain.model.DataUsageLogic
import com.yieyu.core.domain.repository.DataUsageRepository
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.buffer

/**
 * 请求级流量归类标记：下载等「域名看不出平台/类别」的请求
 * 在发出前打上，拦截器优先认标记，没标记按域名归类、类别记接口。
 */
data class DataUsageTag(
    val platformKey: String,
    val category: DataCategory,
)

/**
 * OkHttp 流量计量（network 拦截器）：数响应体实际流过的字节。
 *
 * 挂 network 层而不是 application 层：重定向每一跳都数、
 * gzip 解压前的线上字节也数，更接近真实流量。
 * 请求体只数已知长度（接口 POST 都很小）；响应头/TLS 开销不数，
 * 报告页如实标注口径。计量失败绝不影响请求本身。
 */
class DataUsageInterceptor(
    private val repository: DataUsageRepository,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val tag = request.tag(DataUsageTag::class.java)
        val platformKey = tag?.platformKey
            ?: DataUsageLogic.platformKeyForHost(request.url.host)
        val category = tag?.category ?: DataCategory.API

        val requestBytes = runCatching {
            request.body?.contentLength()?.takeIf { it > 0L } ?: 0L
        }.getOrDefault(0L)
        if (requestBytes > 0L) {
            runCatching { repository.record(platformKey, category, requestBytes) }
        }

        val response = chain.proceed(request)
        val body = response.body ?: return response
        return response.newBuilder()
            .body(CountingResponseBody(body) { bytes ->
                runCatching { repository.record(platformKey, category, bytes) }
            })
            .build()
    }

    /** 包装响应体：边读边数，攒够一块或读完/关闭时上报 */
    private class CountingResponseBody(
        private val delegate: ResponseBody,
        private val onBytes: (Long) -> Unit,
    ) : ResponseBody() {

        private var bufferedSource: BufferedSource? = null

        override fun contentType(): MediaType? = delegate.contentType()

        override fun contentLength(): Long = delegate.contentLength()

        override fun source(): BufferedSource {
            bufferedSource?.let { return it }
            val counting = CountingSource(delegate.source(), onBytes)
            return counting.buffer().also { bufferedSource = it }
        }
    }

    private class CountingSource(
        delegate: Source,
        private val onBytes: (Long) -> Unit,
    ) : ForwardingSource(delegate) {

        private var pending = 0L

        override fun read(sink: Buffer, byteCount: Long): Long {
            val read = super.read(sink, byteCount)
            if (read > 0L) {
                pending += read
                if (pending >= REPORT_CHUNK_BYTES) flush()
            } else if (read == -1L) {
                flush()
            }
            return read
        }

        override fun close() {
            flush()
            super.close()
        }

        private fun flush() {
            if (pending <= 0L) return
            val bytes = pending
            pending = 0L
            onBytes(bytes)
        }

        private companion object {
            /** 攒满 128KB 上报一次，下载大文件不逐块打扰计量层 */
            const val REPORT_CHUNK_BYTES = 128L * 1024L
        }
    }
}
