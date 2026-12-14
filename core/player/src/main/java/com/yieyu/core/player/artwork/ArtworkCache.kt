package com.yieyu.core.player.artwork

import com.yieyu.core.domain.repository.ArtworkSource
import com.yieyu.core.player.cache.CacheLeases
import java.io.File
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * 封面磁盘缓存。
 *
 * ## 为什么在播放侧做缓存，而不在通知栏里现场下载
 * 通知栏是"已经在出声之后"才画的，那时再下载意味着：
 * 切歌瞬间封面是空的，网络一抖就永远空着。
 * 所以缓存放在**队列构建**和**预取**这两处：
 * - 建 MediaItem 时命中缓存 → `artworkUri` 给缓存文件的 content URI，
 *   封面字节不走 MediaSession 的 Binder 广播（管道等效加大，UI/通知/锁屏
 *   按 URI 读原图，不降质）；`artworkData` 内嵌只作 URI 不可用时的兜底，
 *   且封顶 256KB（见 ExoMusicPlayer.MAX_EMBEDDED_ARTWORK_BYTES）
 * - 没命中就先预取到磁盘，等这首成为当前曲时自然就有
 *
 * ## 不做什么
 * - 不处理缩放：那是通知栏的事（Provider 里 inSampleSize 采样解码 + 单条目缓存）
 * - 不做内存缓存：原图在磁盘上，显示方按 URI 解码
 * - 不保证"当前正在播放的那首立刻有图"：换 MediaItem 会重新准备，宁可少一张图也不出毛刺
 *
 * 纯 `java.io.File` 实现，不依赖 Android，所以能在 JVM 单测里跑。
 */
class ArtworkCache(
    private val dir: File,
    private val maxBytes: Int = MAX_FILE_BYTES,
    private val maxFiles: Int = MAX_FILES,
) {

    /** 按 URL single-flight：同图只下一次，不同图并行但全局限流（旧实现全局锁串行所有下载） */
    private class KeyLock {
        val mutex = Mutex()
        var refs = 0
    }

    private val keyLocks = ConcurrentHashMap<String, KeyLock>()
    private val downloadSemaphore = Semaphore(MAX_CONCURRENT_DOWNLOADS)

    /**
     * 展示租约：当前曲封面展示中持有，清缓存/LRU 淘汰不抽图——
     * 清理撞上已租约文件挂 pending-delete，展示结束（切歌/stop）
     * 释放后才删。租约键 = 缓存文件名。
     */
    private val leases = CacheLeases()

    /** 负缓存：坏图/超大/拉不到的 URL 短期内不重下，免得每次预取都打一遍网络 */
    private val negativeCache = ConcurrentHashMap<String, Long>()

    /**
     * 同步读缓存（命中且是合法图片才返回）。建 MediaItem 时调用，必须快。
     * [limitBytes] 比缓存上限更小时先按文件长度挡掉再读：主线程建队列时
     * 不为一张注定嵌不进 MediaItem 的大图白读几 MB 磁盘。
     */
    fun peek(url: String?, limitBytes: Int = maxBytes): ByteArray? {
        if (url.isNullOrBlank()) return null
        val file = fileFor(url)
        if (!file.isFile) return null
        if (file.length() <= 0L || file.length() > minOf(maxBytes, limitBytes)) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (!looksLikeImage(bytes)) {
            // 坏文件（下载被截断/服务端返回了 html）：删掉，别让下次又白读一遍。
            // 删除前确认文件没被并发 ensure 换成新文件，避免误删刚写好的封面。
            val lengthBefore = file.length()
            val modifiedBefore = file.lastModified()
            if (file.length() == lengthBefore && file.lastModified() == modifiedBefore &&
                !leases.isLeased(file.name)
            ) {
                runCatching { file.delete() }
            }
            return null
        }
        // mtime 只为 LRU 淘汰：一天更新一次足够，别每次 peek 都写元数据
        val now = System.currentTimeMillis()
        if (now - file.lastModified() > MTIME_REFRESH_MS) {
            runCatching { file.setLastModified(now) }
        }
        return bytes
    }

    /**
     * 同步查缓存文件（只读文件头校验，不整图读进内存）：建 MediaItem 时
     * 拿它拼 content URI 走文件管道，原图多大都不进 Binder。
     * 坏文件与 [peek] 同口径删除。
     */
    fun peekFile(url: String?): File? {
        if (url.isNullOrBlank()) return null
        val file = fileFor(url)
        if (!file.isFile) return null
        if (file.length() <= 0L || file.length() > maxBytes) return null
        val head = runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(12)
                var read = 0
                while (read < buf.size) {
                    val n = input.read(buf, read, buf.size - read)
                    if (n < 0) break
                    read += n
                }
                buf.copyOf(read)
            }
        }.getOrNull() ?: return null
        if (!looksLikeImage(head)) {
            val lengthBefore = file.length()
            val modifiedBefore = file.lastModified()
            if (file.length() == lengthBefore && file.lastModified() == modifiedBefore &&
                !leases.isLeased(file.name)
            ) {
                runCatching { file.delete() }
            }
            return null
        }
        val now = System.currentTimeMillis()
        if (now - file.lastModified() > MTIME_REFRESH_MS) {
            runCatching { file.setLastModified(now) }
        }
        return file
    }

    /** 保证缓存里有这张图并返回文件（显示方按文件/URI 解码原图，不经字节传递） */
    suspend fun ensureFile(url: String?, source: ArtworkSource): File? {
        if (url.isNullOrBlank()) return null
        withContext(Dispatchers.IO) { peekFile(url) }?.let { return it }
        ensure(url, source) ?: return null
        return withContext(Dispatchers.IO) { peekFile(url) }
    }

    /**
     * 保证缓存里有这张图：命中直接返回；否则下载、校验、落盘。
     * 同 URL 并发只下载一次；不同 URL 并行但全局最多 [MAX_CONCURRENT_DOWNLOADS] 个。
     * 磁盘读写切 IO，不占调用方（主）线程。
     */
    suspend fun ensure(url: String?, source: ArtworkSource): ByteArray? {
        if (url.isNullOrBlank()) return null
        withContext(Dispatchers.IO) { peek(url) }?.let { return it }
        val now = System.currentTimeMillis()
        negativeCache[url]?.let { expiresAt ->
            if (now < expiresAt) return null
            negativeCache.remove(url, expiresAt)
        }
        val keyLock = synchronized(keyLocks) {
            keyLocks.getOrPut(url) { KeyLock() }.also { it.refs++ }
        }
        try {
            return keyLock.mutex.withLock {
                withContext(Dispatchers.IO) { peek(url) }?.let { return@withLock it }
                val fetched = try {
                    downloadSemaphore.withPermit { source.fetch(url) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (fetched == null || fetched.isEmpty() || fetched.size > maxBytes ||
                    !looksLikeImage(fetched)
                ) {
                    negativeCache[url] = System.currentTimeMillis() + NEGATIVE_TTL_MS
                    return@withLock null
                }
                negativeCache.remove(url)
                withContext(Dispatchers.IO) {
                    writeAtomically(url, fetched)
                    prune()
                }
                fetched
            }
        } finally {
            synchronized(keyLocks) {
                keyLock.refs--
                if (keyLock.refs <= 0) keyLocks.remove(url, keyLock)
            }
        }
    }

    /**
     * 封面展示中持有租约：文件在才给。持有期间 clear/LRU 淘汰
     * 不删这张图（pending-delete），切歌/stop 时 close。
     */
    fun acquire(url: String?): CacheLeases.Lease? {
        if (url.isNullOrBlank()) return null
        val file = fileFor(url)
        return if (file.isFile) leases.acquire(file.name) else null
    }

    /** 缓存文件路径（测试与诊断用） */
    fun fileFor(url: String): File = File(dir, keyOf(url) + SUFFIX)

    /** 当前缓存了多少个文件 */
    fun count(): Int = runCatching { cachedFiles().size }.getOrDefault(0)

    /** 缓存总占用字节（设置页统计用；含未清掉的 tmp，它们也是真占用） */
    fun sizeBytes(): Long = runCatching {
        dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
    }.getOrDefault(0L)

    /**
     * 清空封面缓存，但保留 [keepUrl] 对应的那张（正在播放的封面：
     * 删了通知栏/锁屏下一次重绘就没图，还要重新下载）。
     * 展示租约持有的文件挂 pending-delete，释放后才删（keepUrl
     * 之外的展示方——小部件/锁屏——同样不被抽图）。
     * 正在写入的 tmp（1 分钟内动过）也不碰，避免和 ensure 的原子写打架。
     */
    fun clearExcept(keepUrl: String?) {
        val keepName = keepUrl?.takeIf { it.isNotBlank() }?.let { fileFor(it).name }
        val now = System.currentTimeMillis()
        runCatching {
            dir.listFiles()?.forEach { file ->
                if (!file.isFile || file.name == keepName) return@forEach
                if (file.name.endsWith(".tmp") && now - file.lastModified() < 60_000L) {
                    return@forEach
                }
                leases.deleteWhenUnleased(file.name) {
                    runCatching { file.delete() }
                }
            }
        }
        negativeCache.clear()
    }

    // ---------------------------------------------------------------- 内部

    private fun writeAtomically(url: String, bytes: ByteArray) {
        runCatching {
            if (!dir.isDirectory && !dir.mkdirs()) return
            val target = fileFor(url)
            // tmp 带线程后缀：并发写同图不互相踩；rename 用 REPLACE_EXISTING 原子替换，
            // 没有 delete-then-rename 的文件短暂不存在窗口
            val tmp = File(dir, target.name + "." + Thread.currentThread().id + ".tmp")
            tmp.writeBytes(bytes)
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                if (!tmp.renameTo(target)) tmp.delete()
            }
            // 新一代封面已落盘：旧 pending-delete 作废，不删新图
            if (target.isFile) leases.cancelPending(target.name)
        }
    }

    /**
     * 按数量 + 总字节双裁剪（120 张 x 8MB 上限是 960MB，不能只看
     * 数量），顺带清过期 tmp。最旧的未租约文件先淘汰，展示中
     * 的封面计入配额但不删——配额靠删次旧的达成，实在全被
     * 租约占住时暂时超限，等展示结束下一轮再裁。
     */
    private fun prune() {
        runCatching {
            val now = System.currentTimeMillis()
            dir.listFiles()?.filter {
                it.isFile && it.name.endsWith(".tmp") && now - it.lastModified() > TMP_MAX_AGE_MS
            }?.forEach { runCatching { it.delete() } }
            val files = cachedFiles().sortedBy { it.lastModified() }
            var count = files.size
            var totalBytes = files.sumOf { it.length() }
            for (file in files) {
                if (count <= maxFiles && totalBytes <= MAX_TOTAL_BYTES) break
                if (leases.isLeased(file.name)) continue
                val size = file.length()
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    count--
                    totalBytes -= size
                }
            }
        }
    }

    private fun cachedFiles(): List<File> =
        dir.listFiles()?.filter { it.isFile && it.name.endsWith(SUFFIX) }.orEmpty()

    private fun keyOf(url: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(url.toByteArray())
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    /**
     * 只认三种头：JPEG、PNG、WebP。
     *
     * 为什么要校验：解析服务偶发返回 `{"code":404,...}` 这种 html/json，
     * 体积小、HTTP 200，塞进 artworkData 会在解码时抛异常或画成黑块。
     */
    private fun looksLikeImage(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        val jpeg = bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        val png = bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte()
        val webp = bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        val gif = bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == '8'.code.toByte()
        // AVIF: ftyp box，品牌 avif/avis
        val avif = bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte() &&
            bytes[8] == 'a'.code.toByte() && bytes[9] == 'v'.code.toByte() &&
            bytes[10] == 'i'.code.toByte()
        return jpeg || png || webp || gif || avif
    }

    companion object {
        /** cacheDir 下的封面缓存目录名：缓存统计/清理（app）靠它认领这份占用 */
        const val DIR_NAME = "artwork"

        /** 单张上限：8MB，原图高清封面完整落盘走文件管道，不为 Binder 降质 */
        const val MAX_FILE_BYTES = 8 * 1024 * 1024

        /** 最多留 120 张（约 20MB 上限内的现实值），超出按最近使用淘汰 */
        const val MAX_FILES = 120

        private const val SUFFIX = ".img"
        private const val MAX_CONCURRENT_DOWNLOADS = 3
        private const val MAX_TOTAL_BYTES = 64L * 1024 * 1024
        private const val NEGATIVE_TTL_MS = 10 * 60 * 1000L
        private const val MTIME_REFRESH_MS = 24 * 60 * 60 * 1000L
        private const val TMP_MAX_AGE_MS = 60 * 60 * 1000L
    }
}
