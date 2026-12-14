package com.yieyu.core.player.artwork

import com.yieyu.core.domain.repository.ArtworkSource
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 封面缓存契约测试。
 *
 * 这四条错了，真机上就是"通知栏永远没图"或者"通知栏一张黑图"：
 * 1. 没缓存时不乱返回
 * 2. 下到真图才落盘，坏数据（html/json）一律拒绝
 * 3. 超限拒绝，不把几十兆塞进 artworkData
 * 4. 超过上限按最近的淘汰，别无限占地方
 */
class ArtworkCacheTest {

    private lateinit var dir: File

    /** 一个假的下载器：按 URL 查表返回字节，并记录被请求了几次 */
    private class FakeSource(private val table: Map<String, ByteArray?>) : ArtworkSource {
        val calls = mutableListOf<String>()
        override suspend fun fetch(url: String): ByteArray? {
            calls += url
            return table[url]
        }
    }

    private fun jpeg(size: Int = 64): ByteArray = ByteArray(size).also {
        it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[2] = 0xFF.toByte()
    }

    private fun png(size: Int = 64): ByteArray = ByteArray(size).also {
        it[0] = 0x89.toByte(); it[1] = 'P'.code.toByte()
        it[2] = 'N'.code.toByte(); it[3] = 'G'.code.toByte()
    }

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "artwork-test-" + System.nanoTime())
        dir.mkdirs()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun peek_whenEmpty_returnsNull() {
        val cache = ArtworkCache(dir)
        assertNull(cache.peek("https://example.com/a.jpg"))
        assertNull("空 URL 不该返回东西", cache.peek(null))
        assertNull(cache.peek(""))
    }

    @Test
    fun ensure_downloadsOnceThenServesFromDisk() = runBlocking {
        val bytes = jpeg()
        val source = FakeSource(mapOf("https://example.com/a.jpg" to bytes))
        val cache = ArtworkCache(dir)

        assertArrayEquals(bytes, cache.ensure("https://example.com/a.jpg", source))
        assertArrayEquals("第二次必须走磁盘，不再下载", bytes, cache.ensure("https://example.com/a.jpg", source))
        assertEquals("只该下载一次", 1, source.calls.size)
        assertArrayEquals("peek 也要能读到", bytes, cache.peek("https://example.com/a.jpg"))
    }

    @Test
    fun ensure_rejectsNonImageAndDoesNotCacheIt() = runBlocking {
        val html = "<html>404 page not found</html>".toByteArray()
        val source = FakeSource(mapOf("https://example.com/x.jpg" to html))
        val cache = ArtworkCache(dir)

        assertNull("非图片必须拒绝", cache.ensure("https://example.com/x.jpg", source))
        assertNull("不能落盘", cache.peek("https://example.com/x.jpg"))
    }

    @Test
    fun ensure_rejectsOversizedImage() = runBlocking {
        val huge = jpeg(ArtworkCache.MAX_FILE_BYTES + 1)
        val source = FakeSource(mapOf("https://example.com/big.jpg" to huge))
        val cache = ArtworkCache(dir)

        assertNull("超过单张上限必须拒绝", cache.ensure("https://example.com/big.jpg", source))
        assertEquals(0, cache.count())
    }

    @Test
    fun ensure_whenDownloadFails_returnsNull() = runBlocking {
        val source = FakeSource(mapOf("https://example.com/none.jpg" to null))
        val cache = ArtworkCache(dir)
        assertNull(cache.ensure("https://example.com/none.jpg", source))
        assertEquals(0, cache.count())
    }

    @Test
    fun peek_deletesCorruptedFile() {
        val cache = ArtworkCache(dir)
        val url = "https://example.com/broken.jpg"
        cache.fileFor(url).writeBytes(ByteArray(32)) // 没有图片头 = 半个文件
        assertNull(cache.peek(url))
        assertTrue("坏文件要删掉，别每次都白读", !cache.fileFor(url).exists())
    }

    @Test
    fun prune_keepsOnlyNewestFiles() = runBlocking {
        val table = (1..5).associate { "https://example.com/$it.jpg" to png() }
        val source = FakeSource(table)
        val cache = ArtworkCache(dir, maxFiles = 3)

        table.keys.forEach { url ->
            cache.ensure(url, source)
            // 让修改时间有区分度：裁剪按最近使用排序
            cache.fileFor(url).setLastModified(System.nanoTime() / 1_000_000 + it_index(url))
        }

        assertEquals("只该留 3 个", 3, cache.count())
        assertNull("最旧的应该被淘汰", cache.peek("https://example.com/1.jpg"))
        assertTrue("最新的必须还在", cache.peek("https://example.com/5.jpg") != null)
    }

    @Test
    fun peekFile_largeOriginal_returnsFileWithoutByteCap() = runBlocking {
        // 1MB 原图：超过 256KB 内嵌兜底封顶，但文件管道必须完整保留不降质
        val bytes = jpeg(1024 * 1024)
        val source = FakeSource(mapOf("https://example.com/hd.jpg" to bytes))
        val cache = ArtworkCache(dir)
        val file = cache.ensureFile("https://example.com/hd.jpg", source)
        assertTrue("ensureFile 必须返回落盘原图", file != null && file.isFile)
        assertEquals(bytes.size.toLong(), file!!.length())
        assertEquals(file, cache.peekFile("https://example.com/hd.jpg"))
        assertNull("内嵌兜底口径仍封顶", cache.peek("https://example.com/hd.jpg", 256 * 1024))
    }

    private fun it_index(url: String): Long = url.substringAfterLast('/').substringBefore('.').toLong()

    @Test
    fun sameUrl_mapsToStableFile() {
        val cache = ArtworkCache(dir)
        val a = cache.fileFor("https://example.com/a.jpg")
        val b = cache.fileFor("https://example.com/a.jpg")
        assertEquals(a.name, b.name)
        assertTrue("文件名不能带斜杠等危险字符", !a.name.contains("/"))
    }
}
