package com.yieyu.core.player.artwork

import com.yieyu.core.domain.repository.ArtworkSource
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

/** 封面磁盘缓存。## 为什么在播放侧做缓存，而不在通知栏里现场下载通知栏是"已经在出声之后"才画的，那时再下载意味着：
 * 切歌瞬间封面是空的，网络一抖就永远空着。 */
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

    /** 负缓存：坏图/超大/拉不到的 URL 短期内不重下，免得每次预取都打一遍网络 */
    private val negativeCache = ConcurrentHashMap<String, Long>()

    /** 同步读缓存（命中且是合法图片才返回）。建 MediaItem 时调用，必须快。 */
    fun peek(url: String?, limitBytes: Int = maxBytes): ByteArray? {
        val file = candidateFile(url, minOf(maxBytes, limitBytes))
            ?: return null
        val bytes = runCatching { file.readBytes() }.getOrNull()
            ?: return null
        bytes.takeUnless { looksLikeImage(it) }?.let {
            // 坏文件（下载被截断/服务端返回了 html）：删掉，别让下次又白读一遍
            deleteIfUnchanged(file)
            return null
        }
        refreshMtime(file)
        return bytes
    }

    /** 同步查缓存文件（只读文件头校验，不整图读进内存）：建 MediaItem 时拿它拼 content URI 走文件管道，
     * 原图多大都不进 Binder。坏文件与 [peek] 同口径删除。 */
    fun peekFile(url: String?): File? {
        val file = candidateFile(url, maxBytes) ?: return null
        val head = runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(12)
                var read = 0
                generateSequence {
                    (buf.size - read).takeIf { it > 0 }
                        ?.let { input.read(buf, read, it) }
                        ?.takeIf { it >= 0 }
                }.forEach { read += it }
                buf.copyOf(read)
            }
        }.getOrNull() ?: return null
        head.takeUnless { looksLikeImage(it) }?.let {
            deleteIfUnchanged(file)
            return null
        }
        refreshMtime(file)
        return file
    }

    // 候选缓存文件：URL 非空、文件在、大小在 (0, limit] 内才算数
    private fun candidateFile(url: String?, limitBytes: Int): File? =
        url?.takeUnless { it.isBlank() }?.let { fileFor(it) }
            ?.takeIf { it.isFile && it.length() in 1..limitBytes.toLong() }

    // 删除前确认文件没被并发 ensure 换成新文件，避免误删刚写好的封面
    private fun deleteIfUnchanged(file: File) {
        val lengthBefore = file.length()
        val modifiedBefore = file.lastModified()
        file.takeIf {
            it.length() == lengthBefore &&
                it.lastModified() == modifiedBefore
        }?.let { runCatching { it.delete() } }
    }

    // mtime 只为 LRU 淘汰：一天更新一次足够，别每次 peek 都写元数据
    private fun refreshMtime(file: File) {
        val now = System.currentTimeMillis()
        file.takeIf { now - it.lastModified() > MTIME_REFRESH_MS }
            ?.let { runCatching { it.setLastModified(now) } }
    }

    /** 保证缓存里有这张图并返回文件（显示方按文件/URI 解码原图，不经字节传递） */
    suspend fun ensureFile(url: String?, source: ArtworkSource): File? {
        val url = url?.takeUnless { it.isBlank() } ?: return null
        withContext(Dispatchers.IO) { peekFile(url) }?.let { return it }
        ensure(url, source) ?: return null
        return withContext(Dispatchers.IO) { peekFile(url) }
    }

    /** 保证缓存里有这张图：命中直接返回；否则下载、校验、落盘。同 URL 并发只下载一次；
     * 不同 URL 并行但全局最多 [MAX_CONCURRENT_DOWNLOADS] 个。磁盘读写切 IO，不占调用方（主）线程。 */
    suspend fun ensure(url: String?, source: ArtworkSource): ByteArray? {
        val url = url?.takeUnless { it.isBlank() } ?: return null
        withContext(Dispatchers.IO) { peek(url) }?.let { return it }
        val now = System.currentTimeMillis()
        negativeCache[url]?.also { expiresAt ->
            expiresAt.takeIf { now < it }?.let { return null }
            negativeCache.remove(url, expiresAt)
        }
        val keyLock = synchronized(keyLocks) {
            keyLocks.getOrPut(url) { KeyLock() }.also { it.refs++ }
        }
        try {
            return keyLock.mutex.withLock {
                withContext(Dispatchers.IO) { peek(url) }?.let { return@withLock it }
                val downloaded = try {
                    downloadSemaphore.withPermit { source.fetch(url) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                val fetched = downloaded?.takeIf {
                    it.isNotEmpty() && it.size <= maxBytes &&
                        looksLikeImage(it)
                } ?: run {
                    negativeCache[url] =
                        System.currentTimeMillis() + NEGATIVE_TTL_MS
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
                keyLock.takeIf { it.refs <= 0 }
                    ?.let { keyLocks.remove(url, it) }
            }
        }
    }

    /** 缓存文件路径（测试与诊断用） */
    fun fileFor(url: String): File = File(dir, keyOf(url) + SUFFIX)

    /** 当前缓存了多少个文件 */
    fun count(): Int = runCatching { cachedFiles().size }.getOrDefault(0)

    /** 缓存总占用字节（设置页统计用；含未清掉的 tmp，它们也是真占用） */
    fun sizeBytes(): Long = runCatching {
        dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
    }.getOrDefault(0L)

    /** 清空封面缓存，但保留 [keepUrl] 对应的那张（正在播放的封面：删了通知栏/锁屏下一次重绘就没图，
     * 还要重新下载）。正在写入的 tmp（1 分钟内动过）也不碰，避免和 ensure 的原子写打架。 */
    fun clearExcept(keepUrl: String?) {
        val keepName = keepUrl?.takeIf { it.isNotBlank() }?.let { fileFor(it).name }
        val now = System.currentTimeMillis()
        runCatching {
            dir.listFiles()?.filter { file ->
                file.isFile && file.name != keepName &&
                    !(file.name.endsWith(".tmp") &&
                        now - file.lastModified() < 60_000L)
            }?.forEach { file -> runCatching { file.delete() } }
        }
        negativeCache.clear()
    }

    // ---------------------------------------------------------------- 内部

    private fun writeAtomically(url: String, bytes: ByteArray) {
        runCatching {
            dir.takeIf { it.isDirectory || it.mkdirs() }
                ?: return@runCatching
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
                tmp.takeUnless { it.renameTo(target) }?.delete()
            }
        }
    }

    /** 按数量 + 总字节双裁剪（120 张 x 8MB 上限是 960MB，不能只看数量），顺带清过期 tmp */
    private fun prune() {
        runCatching {
            val now = System.currentTimeMillis()
            dir.listFiles()?.filter {
                it.isFile && it.name.endsWith(".tmp") && now - it.lastModified() > TMP_MAX_AGE_MS
            }?.forEach { runCatching { it.delete() } }
            val files = cachedFiles().sortedByDescending { it.lastModified() }
            var totalBytes = 0L
            files.forEachIndexed { index, file ->
                totalBytes += file.length()
                file.takeIf {
                    index >= maxFiles || totalBytes > MAX_TOTAL_BYTES
                }?.let { runCatching { it.delete() } }
            }
        }
    }

    private fun cachedFiles(): List<File> =
        dir.listFiles()?.filter { it.isFile && it.name.endsWith(SUFFIX) }.orEmpty()

    private fun keyOf(url: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(url.toByteArray())
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    /** 只认三种头：JPEG、PNG、WebP。 */
    private fun looksLikeImage(bytes: ByteArray): Boolean {
        val bytes = bytes.takeIf { it.size >= 12 } ?: return false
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
