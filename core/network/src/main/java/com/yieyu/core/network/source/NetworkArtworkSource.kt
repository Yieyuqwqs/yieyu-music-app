package com.yieyu.core.network.source

import com.yieyu.core.domain.repository.ArtworkSource
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer

/**
 * 封面下载：有上限、有超时、失败静默。
 *
 * ## 为什么不用图片库
 * 我们只需要**原始字节**落进封面磁盘缓存，MediaItem 只带文件 content URI，
 * 通知栏和系统媒体面板按 URI 读原图，字节不走 Binder。
 * Coil 那套是给 Compose 画图用的，这里引进来只是多一条依赖和一个线程池。
 *
 * ## 为什么先读 contentLength 再读内容
 * CDN 有时会返回 200 但内容是几十兆的原始图。先看声明长度，超限连读都不读——
 * 既不浪费流量，也不会因为一次加载把内存顶爆（这会表现为"播着播着被杀"）。
 */
@Singleton
class NetworkArtworkSource @Inject constructor(
    private val client: OkHttpClient,
) : ArtworkSource {

    override suspend fun fetch(url: String): ByteArray? = withContext(Dispatchers.IO) {
        // 封面地址常是 http：先升级 https，否则会被明文守卫拦下、通知栏永远没封面
        val target = SourceProtocol.toHttps(url.trim())
        if (!SourceProtocol.isValidHttpUrl(target)) return@withContext null
        try {
            val request = Request.Builder().url(target).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                // 错误页（HTML/JSON）不是封面，塞进 artworkData 只会让系统解码失败
                val type = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
                if (type != null && !type.startsWith("image/") && type != "application/octet-stream") {
                    return@use null
                }
                val body = response.body ?: return@use null
                if (body.contentLength() > MAX_BYTES) return@use null
                // 边读边计数：有些不老实的服务端不给 contentLength（返回 -1）
                val buffer = Buffer()
                while (buffer.size < MAX_BYTES) {
                    if (body.source().read(buffer, CHUNK) == -1L) break
                }
                if (buffer.size > MAX_BYTES || buffer.size == 0L) {
                    null
                } else {
                    buffer.readByteArray()
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private companion object {
        const val MAX_BYTES = 8L * 1024 * 1024
        const val CHUNK = 8L * 1024
    }
}
