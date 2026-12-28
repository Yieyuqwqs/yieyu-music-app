package com.yieyu.music

import android.content.Context
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.OfflineAudioCache
import com.yieyu.core.player.artwork.ArtworkCache
import com.yieyu.core.player.playback.UrlResolver
import com.yieyu.core.ui.ImageLoaderHolder
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import com.yieyu.core.domain.util.catching

/** 设置页的缓存占用分类。口径写在明处，不凑数：[playbackBytes]：流式播放本身没有磁盘媒体缓存，恒为 0；
 * 播放链接缓存只在内存里（[cachedUrlCount] 条），不占磁盘。 */
data class CacheUsage(
    val playbackBytes: Long = 0L,
    val smartBytes: Long = 0L,
    val coverBytes: Long = 0L,
    val downloadBytes: Long = 0L,
    val otherBytes: Long = 0L,
    /** 内存里的播放链接缓存条数 */
    val cachedUrlCount: Int = 0,
    val downloadFileCount: Int = 0,
    /** 排队/下载中/暂停的任务数（清理受保护） */
    val activeDownloadCount: Int = 0,
    val finishedDownloadCount: Int = 0,
) {
    /** 可清理缓存总量（不含下载文件） */
    val totalCacheBytes: Long get() = playbackBytes + coverBytes + otherBytes
}

/** 缓存统计与统一清理。 */
@Singleton
class CacheManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloads: DownloadRepository,
    private val imageLoaderHolder: ImageLoaderHolder,
    private val urlResolver: UrlResolver,
    private val artworkCache: ArtworkCache,
    private val player: MusicPlayer,
) {

    /** 同步统计（文件遍历 + SAF 查询），调用方放 IO 线程 */
    fun usage(): CacheUsage {
        val downloadUsage = catching { downloads.downloadFilesUsage() }.getOrNull()
        val artworkBytes = artworkCache.sizeBytes()
        val coilBytes = imageLoaderHolder.diskCacheSizeBytes()
        val smartBytes = dirSize(File(context.cacheDir, OfflineAudioCache.DIR_NAME))
        val cacheTotal = dirSize(context.cacheDir) + dirSize(context.externalCacheDir)
        // Coil 默认磁盘缓存在 cacheDir/image_cache，已含在 cacheTotal 里；
        // other = 总量减去封面与智能缓存，减出负数说明口径对不上，钳到 0 不报假数
        val other = (cacheTotal - artworkBytes - coilBytes - smartBytes).coerceAtLeast(0L)
        return CacheUsage(
            playbackBytes = 0L,
            smartBytes = smartBytes,
            coverBytes = artworkBytes + coilBytes,
            downloadBytes = downloadUsage?.bytes ?: 0L,
            otherBytes = other,
            cachedUrlCount = catching { urlResolver.size() }.getOrDefault(0),
            downloadFileCount = downloadUsage?.fileCount ?: 0,
            activeDownloadCount = downloadUsage?.activeCount ?: 0,
            finishedDownloadCount = downloadUsage?.finishedCount ?: 0,
        )
    }

    /** 统一清缓存：播放链接缓存（内存）+ Coil 图片缓存 + 封面缓存（保留当前曲封面）+ 其他
     * cacheDir 占用。不删下载文件。同步 IO，调用方放 IO 线程。 */
    fun clearCache() {
        catching { urlResolver.clearAll() }
        catching { imageLoaderHolder.clear() }
        artworkCache.clearExcept(player.state.value.currentSong?.coverUrl)
        clearDirContents(
            context.cacheDir,
            keepTopLevel = setOf(ArtworkCache.DIR_NAME, COIL_DIR, OfflineAudioCache.DIR_NAME),
        )
        clearDirContents(context.externalCacheDir, keepTopLevel = emptySet())
    }

    /** 执行缓存上限：可清理缓存（封面+图片+其他，不含下载文件）超过[limitMb] 时淘汰到上限以内，
     * 返回淘汰后占用字节。 */
    fun enforceLimit(limitMb: Int): Long {
        (limitMb <= 0).takeIf { it }?.let { _ -> return usage().totalCacheBytes }
        val limitBytes = limitMb.toLong() * 1024L * 1024L
        var total = usage().totalCacheBytes
        (total <= limitBytes).takeIf { it }?.let { _ -> return total }
        // 1) 其他缓存最旧优先逐个删（跳过封面/Coil 目录与新鲜文件）
        val now = System.currentTimeMillis()
        val candidates = mutableListOf<File>()
        collectFiles(
            context.cacheDir,
            setOf(ArtworkCache.DIR_NAME, COIL_DIR, OfflineAudioCache.DIR_NAME),
            candidates,
        )
        collectFiles(context.externalCacheDir, emptySet(), candidates)
        candidates.sortBy { it.lastModified() }
        candidates.asSequence()
            .takeWhile { total > limitBytes }
            .filter { now - it.lastModified() >= FRESH_FILE_MS }
            .forEach { file ->
                val size = file.length()
                catching { file.delete() }.getOrDefault(false)
                    .takeIf { it }?.let { total -= size }
            }
        // 2) 还超：整清图片/封面缓存（保留当前曲封面）
        total.takeIf { it > limitBytes }?.let {
            catching { imageLoaderHolder.clear() }
            artworkCache.clearExcept(player.state.value.currentSong?.coverUrl)
        }
        return usage().totalCacheBytes
    }

    private fun collectFiles(dir: File?, keepTopLevel: Set<String>, out: MutableList<File>) {
        val root = dir.existingDirectory() ?: return
        catching {
            out += root.listFiles().orEmpty()
                .filterNot { it.name in keepTopLevel }
                .flatMap { child ->
                    child.walkTopDown().filter { it.isFile }.toList()
                }
        }
    }

    /** 删除已完成下载文件（单独确认后才调用）；进行中的任务文件不受影响 */
    fun deleteFinishedDownloads(): Int = downloads.deleteFinishedFiles()

    private fun dirSize(dir: File?): Long {
        val root = dir.existingDirectory() ?: return 0L
        return catching {
            root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
    }

    private fun clearDirContents(dir: File?, keepTopLevel: Set<String>) {
        val root = dir.existingDirectory() ?: return
        val now = System.currentTimeMillis()
        catching {
            root.listFiles().orEmpty()
                .filterNot { it.name in keepTopLevel }
                .forEach { deleteRecursivelySkippingFresh(it, now) }
        }
    }

    /** 递归删除，但跳过 1 分钟内动过的文件（可能正在写）；目录删空了才删目录本身 */
    private fun deleteRecursivelySkippingFresh(file: File, now: Long) {
        file.takeIf { it.isDirectory }?.let { dir ->
            dir.listFiles()?.forEach { deleteRecursivelySkippingFresh(it, now) }
            catching { dir.delete() }
        } ?: (now - file.lastModified()).takeIf { it >= FRESH_FILE_MS }
            ?.let { catching { file.delete() } }
    }

    /** 目录守卫唯一口径：null 或不是目录一律当不存在 */
    private fun File?.existingDirectory(): File? = this?.takeIf { it.isDirectory }

    private companion object {
        /** Coil 2.x 默认磁盘缓存目录名（cacheDir/image_cache） */
        const val COIL_DIR = "image_cache"
        const val FRESH_FILE_MS = 60_000L
    }
}
