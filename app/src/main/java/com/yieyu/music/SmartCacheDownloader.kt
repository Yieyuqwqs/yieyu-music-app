package com.yieyu.music

import com.yieyu.core.domain.util.RangeResponseValidator
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** 智能缓存断点续传：.part 带 Range 续下，拼接前过 [RangeResponseValidator] 校验；
 * 异常拒绝拼接且失败不删 .part，下轮自动续。 */
internal object SmartCacheDownloader {

    data class Result(
        /** 完成后的文件总字节 */
        val totalBytes: Long,
        /** 本次续传起点（200 全量重写时为 0） */
        val resumedFromBytes: Long,
        /** 本次实际下载写入的字节 */
        val downloadedBytes: Long,
    )

    private data class Meta(
        val totalBytes: Long? = null,
        val etag: String? = null,
        val lastModified: String? = null,
    )

    fun download(
        url: String,
        headers: Map<String, String>,
        target: File,
        maxBytes: Long,
    ): Result {
        target.parentFile?.mkdirs()
        var restarted = false
        while (true) {
            var existing = target.takeIf { it.isFile }?.length() ?: 0L
            var meta = readMeta(target)
            // .part 已超上限/超已知总长：续下去永远拼不对，截断重来
            val stale = existing > maxBytes ||
                (meta.totalBytes != null && existing > meta.totalBytes)
            stale.takeIf { it }?.let { _ ->
                target.writeBytes(ByteArray(0))
                clearMeta(target)
                existing = 0L
                meta = Meta()
            }
            val outcome = try {
                downloadOnce(url, headers, target, maxBytes, existing, meta)
            } catch (e: RestartFromScratch) {
                // 416 对不上：.part 与服务器内容已不是一份，截断重来一次
                restarted.takeIf { it }?.let { _ -> throw IllegalStateException(e.message) }
                restarted = true
                target.writeBytes(ByteArray(0))
                continue
            }
            return outcome
        }
    }

    /** 416 且已有字节不等于总长：需要截断重来的内部信号 */
    private class RestartFromScratch(message: String) : Exception(message)

    private fun downloadOnce(
        url: String,
        headers: Map<String, String>,
        target: File,
        maxBytes: Long,
        existing: Long,
        meta: Meta,
    ): Result {
        var currentUrl = url
        var redirects = 0
        while (true) {
            val connection = URL(currentUrl).openConnection() as HttpURLConnection
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            headers
                .filterKeys { it.lowercase() !in MANAGED_HEADERS }
                .forEach { (name, value) -> connection.setRequestProperty(name, value) }
            existing.takeIf { it > 0 }?.let {
                connection.setRequestProperty("Range", "bytes=$existing-")
                (meta.etag ?: meta.lastModified)?.let { validator ->
                    connection.setRequestProperty("If-Range", validator)
                }
            }
            try {
                val code = connection.responseCode
                when {
                    code in 300..399 -> {
                        val location = connection.getHeaderField("Location")
                            ?: throw IllegalStateException("重定向没有目标地址")
                        (++redirects > MAX_REDIRECTS).takeIf { it }?.let { _ ->
                            throw IllegalStateException("重定向次数过多")
                        }
                        currentUrl = URL(URL(currentUrl), location).toString()
                    }
                    code == 416 -> {
                        val total = RangeResponseValidator
                            .parseContentRange(connection.getHeaderField("Content-Range"))
                            ?.total
                        return when {
                            total != null && total == existing && existing > 0 ->
                                Result(existing, existing, downloadedBytes = 0)
                            else -> throw RestartFromScratch(
                                "断点与服务器内容对不上（已有 $existing 字节），重新下载",
                            )
                        }
                    }
                    code == 200 || code == 206 -> {
                        return writeBody(connection, code, target, maxBytes, existing, meta)
                    }
                    else -> throw IllegalStateException("服务器返回 $code")
                }
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun writeBody(
        connection: HttpURLConnection,
        code: Int,
        target: File,
        maxBytes: Long,
        offset: Long,
        meta: Meta,
    ): Result {
        val append = code == 206
        val startAt = offset.takeIf { append } ?: 0L
        val observation = RangeResponseValidator.inspect(
            statusCode = code,
            position = offset,
            expectedTotal = meta.totalBytes.takeIf { append },
            headers = connection.headerFields
                .filterKeys { it != null }
                .mapKeys { it.key!! },
        )
        // 拼接闸门：206 异常一律拒绝写入，.part 原样保留；
        // 200 是全量重写，只拦 gzip（压缩字节落盘必坏）
        val fatal = observation.anomalies.intersect(FATAL_BY_APPEND.getValue(append)) + listOfNotNull(
            RangeResponseValidator.Anomaly.RANGE_GZIP.takeIf {
                connection.getHeaderField("Content-Encoding")
                    ?.split(',')?.any { it.trim().equals("gzip", true) } == true
            },
        )
        // 内容已换了一份（total 对不上/校验子变了）：.part 拼不上新内容，截断从头下而不是每轮都撞同一面墙；
        // 作恶形态（起点错位/gzip 等）仍走下面拒绝拼接、保留断点
        val validatorChanged = listOf(
            meta.etag to connection.getHeaderField("ETag"),
            meta.lastModified to connection.getHeaderField("Last-Modified"),
        ).any { (old, current) -> old != null && current != null && old != current }
        append.takeIf {
            it && (validatorChanged ||
                RangeResponseValidator.Anomaly.CONTENT_RANGE_TOTAL_MISMATCH
                    in observation.anomalies)
        }?.let {
            throw RestartFromScratch("服务器内容已变化，重新下载")
        }
        fatal.isNotEmpty().takeIf { it }?.let { _ ->
            throw IllegalStateException(
                "服务器 Range 响应异常（${fatal.joinToString(",") { it.name }}），" +
                    "已保留断点下次再续",
            )
        }
        val total = observation.range?.total
            ?: connection.contentLengthLong.takeIf { it > 0 }
                ?.let { startAt + it }
        total?.takeIf { it > maxBytes }?.let { _ ->
            throw IllegalStateException("文件超过智能缓存空间上限")
        }
        // 写体之前先记旁车：中途断了也知道这份 .part 是哪份内容
        writeMeta(
            target,
            Meta(
                totalBytes = total,
                etag = connection.getHeaderField("ETag"),
                lastModified = connection.getHeaderField("Last-Modified"),
            ),
        )
        var downloaded = 0L
        connection.inputStream.use { input ->
            FileOutputStream(target, append).use { output ->
                val buffer = ByteArray(BUFFER_BYTES)
                generateSequence { input.read(buffer) }
                    .takeWhile { it >= 0 }
                    .forEach { count ->
                    downloaded += count
                    (startAt + downloaded > maxBytes).takeIf { it }?.let { _ ->
                        throw IllegalStateException("文件超过智能缓存空间上限")
                    }
                    output.write(buffer, 0, count)
                }
            }
        }
        val finalBytes = startAt + downloaded
        when {
            finalBytes <= 0L -> throw IllegalStateException("下载到的是空文件")
            total != null && finalBytes < total -> throw IllegalStateException(
                "下载中断（$finalBytes/$total 字节），断点已保留",
            )
            total != null && finalBytes > total -> throw IllegalStateException(
                "下载字节超过服务器总长（$finalBytes/$total），断点已保留",
            )
        }
        return Result(finalBytes, startAt, downloaded)
    }

    private fun metaFile(target: File): File = File(target.path + META_SUFFIX)

    private fun readMeta(target: File): Meta {
        val fields = runCatching {
            metaFile(target).takeIf { it.isFile }?.readLines().orEmpty()
                .mapNotNull { line ->
                    line.indexOf('=').takeIf { it > 0 }?.let { eq ->
                        line.substring(0, eq) to line.substring(eq + 1)
                    }
                }
                .toMap()
        }.getOrDefault(emptyMap())
        return Meta(
            totalBytes = fields["total"]?.toLongOrNull()?.takeIf { it > 0 },
            etag = fields["etag"]?.takeIf { it.isNotBlank() },
            lastModified = fields["lastModified"]?.takeIf { it.isNotBlank() },
        )
    }

    private fun writeMeta(target: File, meta: Meta) {
        // 旁车只存总长与内容校验子：不存直链、不存 ekey、不存请求头
        val clean = { value: String? ->
            value?.filter { it != '\r' && it != '\n' }?.takeIf { it.isNotBlank() }
        }
        val lines = listOfNotNull(
            meta.totalBytes?.let { "total=$it" },
            clean(meta.etag)?.let { "etag=$it" },
            clean(meta.lastModified)?.let { "lastModified=$it" },
        )
        runCatching {
            when {
                lines.isEmpty() -> metaFile(target).delete()
                else -> metaFile(target).writeText(lines.joinToString("\n"))
            }
        }
    }

    /** 下载完成/条目删除时清旁车（.part 本体由登记改名或删除流程管） */
    fun clearMeta(target: File) {
        runCatching { metaFile(target).delete() }
    }

    private val MANAGED_HEADERS = setOf("range", "accept-encoding", "if-range")
    /** 拼接（206）全闸门；全量重写（200）只拦 gzip */
    private val FATAL_BY_APPEND = mapOf(
        true to setOf(
            RangeResponseValidator.Anomaly.CONTENT_RANGE_MISSING,
            RangeResponseValidator.Anomaly.CONTENT_RANGE_MALFORMED,
            RangeResponseValidator.Anomaly.CONTENT_RANGE_START_MISMATCH,
            RangeResponseValidator.Anomaly.CONTENT_RANGE_TOTAL_MISMATCH,
            RangeResponseValidator.Anomaly.CONTENT_LENGTH_MISMATCH,
            RangeResponseValidator.Anomaly.RANGE_GZIP,
        ),
        false to setOf(RangeResponseValidator.Anomaly.RANGE_GZIP),
    )
    private const val META_SUFFIX = ".meta"
    private const val MAX_REDIRECTS = 5
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val BUFFER_BYTES = 64 * 1024
}
