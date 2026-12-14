package com.yieyu.music

import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 智能缓存断点续传：假服务器逐字节计数——续传只下缺的那段，作恶响应（206 起点错位）不许拼进 .part，
 * 失败保留 .part 下次再续。 */
class SmartCacheDownloaderTest {

    private class FakeServer(
        private val handler: (requestHeaders: Map<String, String>) -> ByteArray,
    ) : AutoCloseable {
        private val socket = ServerSocket(0)
        val requests = CopyOnWriteArrayList<Map<String, String>>()
        @Volatile var bodyBytesSent: Long = 0

        private val worker = thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                client.use { conn ->
                    val reader = conn.getInputStream().bufferedReader()
                    val headers = linkedMapOf<String, String>()
                    var line = reader.readLine()
                    headers["@request"] = line.orEmpty()
                    line = reader.readLine()
                    while (!line.isNullOrEmpty()) {
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            headers[line.substring(0, colon).trim().lowercase()] =
                                line.substring(colon + 1).trim()
                        }
                        line = reader.readLine()
                    }
                    requests += headers
                    val response = handler(headers)
                    // 响应体字节 = 双 CRLF 之后的部分，逐字节计数
                    val split = indexOfHeaderEnd(response)
                    bodyBytesSent += (response.size - split).toLong()
                    conn.getOutputStream().write(response)
                    conn.getOutputStream().flush()
                }
            }
        }

        val url: String get() = "http://127.0.0.1:${socket.localPort}/a.audio"

        override fun close() {
            socket.close()
            worker.join(2_000)
        }

        private fun indexOfHeaderEnd(bytes: ByteArray): Int {
            for (i in 0 until bytes.size - 3) {
                if (bytes[i] == '\r'.code.toByte() && bytes[i + 1] == '\n'.code.toByte() &&
                    bytes[i + 2] == '\r'.code.toByte() && bytes[i + 3] == '\n'.code.toByte()
                ) {
                    return i + 4
                }
            }
            return bytes.size
        }
    }

    private fun response(
        status: String,
        headers: Map<String, String>,
        body: ByteArray,
    ): ByteArray {
        val head = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            headers.forEach { (name, value) -> append(name).append(": ").append(value).append("\r\n") }
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        return head.toByteArray(Charsets.US_ASCII) + body
    }

    private fun content(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }

    private fun partFile(): File {
        val dir = Files.createTempDirectory("smart-cache-test").toFile()
        return File(dir, "song.audio.part")
    }

    @Test
    fun resume_downloadsOnlyMissingBytes() {
        val full = content(1000)
        val part = partFile()
        part.writeBytes(full.copyOfRange(0, 400))
        FakeServer { headers ->
            assertEquals("bytes=400-", headers["range"])
            response(
                "206 Partial Content",
                mapOf("Content-Range" to "bytes 400-999/1000", "ETag" to "\"v1\""),
                full.copyOfRange(400, 1000),
            )
        }.use { server ->
            val result = SmartCacheDownloader.download(server.url, emptyMap(), part, maxBytes = 10_000)
            assertEquals(400L, result.resumedFromBytes)
            assertEquals(600L, result.downloadedBytes)
            assertEquals(1000L, result.totalBytes)
            // 假服务器实发体字节只有缺的那 600，不是整首重下
            assertEquals(600L, server.bodyBytesSent)
            assertArrayEquals(full, part.readBytes())
        }
    }

    @Test
    fun resume_serverIgnoresRange_restartsCleanlyNotAppends() {
        val full = content(1000)
        val part = partFile()
        part.writeBytes(full.copyOfRange(0, 400))
        FakeServer {
            response("200 OK", emptyMap(), full)
        }.use { server ->
            val result = SmartCacheDownloader.download(server.url, emptyMap(), part, maxBytes = 10_000)
            assertEquals(0L, result.resumedFromBytes)
            assertEquals(1000L, result.downloadedBytes)
            assertEquals(1000L, server.bodyBytesSent)
            // 200 全量重写：文件是 1000 不是 400+1000 的拼接垃圾
            assertArrayEquals(full, part.readBytes())
        }
    }

    @Test
    fun resume_evil206WrongStart_rejectedPartRetainedUntouched() {
        val full = content(1000)
        val part = partFile()
        part.writeBytes(full.copyOfRange(0, 400))
        FakeServer {
            response(
                "206 Partial Content",
                mapOf("Content-Range" to "bytes 0-999/1000"),
                full,
            )
        }.use { server ->
            try {
                SmartCacheDownloader.download(server.url, emptyMap(), part, maxBytes = 10_000)
                fail("206 起点错位必须拒绝拼接")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message!!.isNotBlank())
            }
            // 失败不删 .part、也不许把错位字节拼进去：原 400 字节原样保留
            assertArrayEquals(full.copyOfRange(0, 400), part.readBytes())
        }
    }

    @Test
    fun failure_partRetainedForNextResume() {
        val full = content(1000)
        val part = partFile()
        part.writeBytes(full.copyOfRange(0, 400))
        FakeServer {
            response("500 Server Error", emptyMap(), ByteArray(0))
        }.use { server ->
            try {
                SmartCacheDownloader.download(server.url, emptyMap(), part, maxBytes = 10_000)
                fail("500 应如实失败")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message!!.contains("500"))
            }
            assertTrue(part.isFile)
            assertEquals(400L, part.length())
        }
    }

    @Test
    fun resume_alreadyComplete416_downloadsNothing() {
        val full = content(1000)
        val part = partFile()
        part.writeBytes(full)
        FakeServer { headers ->
            assertEquals("bytes=1000-", headers["range"])
            response(
                "416 Range Not Satisfiable",
                mapOf("Content-Range" to "bytes */1000"),
                ByteArray(0),
            )
        }.use { server ->
            val result = SmartCacheDownloader.download(server.url, emptyMap(), part, maxBytes = 10_000)
            assertEquals(1000L, result.resumedFromBytes)
            assertEquals(0L, result.downloadedBytes)
            assertEquals(0L, server.bodyBytesSent)
            assertArrayEquals(full, part.readBytes())
        }
    }

    @Test
    fun freshDownload_writesWholeFileAndMeta() {
        val full = content(700)
        val part = partFile()
        FakeServer { headers ->
            assertEquals(null, headers["range"])
            response("200 OK", mapOf("ETag" to "\"v9\""), full)
        }.use { server ->
            val result = SmartCacheDownloader.download(
                server.url,
                mapOf("Referer" to "https://example.com/", "Range" to "bytes=0-1"),
                part,
                maxBytes = 10_000,
            )
            assertEquals(700L, result.downloadedBytes)
            assertArrayEquals(full, part.readBytes())
            // 调用方自带 Range 不许干扰续传口径，下载器自己管 Range
            assertEquals(null, server.requests[0]["range"])
            assertEquals("https://example.com/", server.requests[0]["referer"])
            assertTrue(File(part.path + ".meta").isFile)
        }
    }

    @Test
    fun resume_contentChanged_restartsFromScratch() {
        val full = content(1000)
        val part = partFile()
        part.writeBytes(full.copyOfRange(0, 400))
        File(part.path + ".meta").writeText("total=1000\netag=\"v1\"")
        FakeServer { headers ->
            when (headers["range"]) {
                // 内容已换：total 变了且 ETag 不同，旧断点拼不上
                "bytes=400-" -> response(
                    "206 Partial Content",
                    mapOf("Content-Range" to "bytes 400-1199/1200", "ETag" to "\"v2\""),
                    content(800),
                )
                else -> response("200 OK", mapOf("ETag" to "\"v2\""), content(1200))
            }
        }.use { server ->
            val result = SmartCacheDownloader.download(server.url, emptyMap(), part, maxBytes = 10_000)
            assertEquals(0L, result.resumedFromBytes)
            assertEquals(1200L, result.totalBytes)
            assertArrayEquals(content(1200), part.readBytes())
            assertEquals(2, server.requests.size)
        }
    }
}
