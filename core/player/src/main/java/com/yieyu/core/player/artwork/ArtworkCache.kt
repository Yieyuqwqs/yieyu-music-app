package com.yieyu.core.player.artwork

import com.yieyu.core.domain.repository.ArtworkSource
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 封面磁盘缓存。
 *
 * ## 为什么在播放侧做缓存，而不在通知栏里现场下载
 * 通知栏是"已经在出声之后"才画的，那时再下载意味着：
 * 切歌瞬间封面是空的，网络一抖就永远空着。
 * 所以缓存放在**队列构建**和**预取**这两处：
 * - 建 MediaItem 时命中缓存 → `artworkData` 直接带上，通知栏第一帧就有图
 * - 没命中就先预取到磁盘，等这首成为当前曲时自然就有
 *
 * ## 不做什么
 * - 不处理缩放/圆角：那是通知栏的事（`RemoteNotificationViews` 已有 inSampleSize 解码）
 * - 不做内存缓存：`artworkData` 本身就被播放器持有，再存一份是浪费
 * - 不保证"当前正在播放的那首立刻有图"：换 MediaItem 会重新准备，宁可少一张图也不出毛刺
 *
 * 纯 `java.io.File` 实现，不依赖 Android，所以能在 JVM 单测里跑。
 */
class ArtworkCache(
    private val dir: File,
    private val maxBytes: Int = MAX_FILE_BYTES,
    private val maxFiles: Int = MAX_FILES,
) {

    private val mutex = Mutex()

    /** 同步读缓存（命中且是合法图片才返回）。建 MediaItem 时调用，必须快。 */
    fun peek(url: String?): ByteArray? {
        if (url.isNullOrBlank()) return null
        val file = fileFor(url)
        if (!file.isFile) return null
        if (file.length() <= 0L || file.length() > maxBytes) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (!looksLikeImage(bytes)) {
            // 坏文件（下载被截断/服务端返回了 html）：删掉，别让下次又白读一遍
            runCatching { file.delete() }
            return null
        }
        runCatching { file.setLastModified(System.currentTimeMillis()) }
        return bytes
    }

    /**
     * 保证缓存里有这张图：命中直接返回；否则下载、校验、落盘。
     * 并发调用只会下载一次（双重检查 + 互斥锁）。
     */
    suspend fun ensure(url: String?, source: ArtworkSource): ByteArray? {
        if (url.isNullOrBlank()) return null
        peek(url)?.let { return it }
        return mutex.withLock {
            peek(url) ?: run {
                val fetched = source.fetch(url) ?: return@withLock null
                if (fetched.isEmpty() || fetched.size > maxBytes) return@withLock null
                if (!looksLikeImage(fetched)) return@withLock null
                writeAtomically(url, fetched)
                prune()
                fetched
            }
        }
    }

    /** 缓存文件路径（测试与诊断用） */
    fun fileFor(url: String): File = File(dir, keyOf(url) + SUFFIX)

    /** 当前缓存了多少个文件 */
    fun count(): Int = runCatching { cachedFiles().size }.getOrDefault(0)

    // ---------------------------------------------------------------- 内部

    private fun writeAtomically(url: String, bytes: ByteArray) {
        runCatching {
            if (!dir.isDirectory && !dir.mkdirs()) return
            val target = fileFor(url)
            val tmp = File(dir, target.name + ".tmp")
            tmp.writeBytes(bytes)
            if (target.exists() && !target.delete()) {
                tmp.delete()
                return
            }
            if (!tmp.renameTo(target)) tmp.delete()
        }
    }

    /** 只按数量裁剪：封面文件本来就小，按字节数是过度设计 */
    private fun prune() {
        runCatching {
            val files = cachedFiles()
            if (files.size <= maxFiles) return
            files.sortedByDescending { it.lastModified() }
                .drop(maxFiles)
                .forEach { runCatching { it.delete() } }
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
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte()
        return jpeg || png || webp
    }

    companion object {
        /** 单张上限：2MB 足够 1024×1024 的封面，再大就只会上传不上去还占内存 */
        const val MAX_FILE_BYTES = 2 * 1024 * 1024

        /** 最多留 120 张（约 20MB 上限内的现实值），超出按最近使用淘汰 */
        const val MAX_FILES = 120

        private const val SUFFIX = ".img"
    }
}
