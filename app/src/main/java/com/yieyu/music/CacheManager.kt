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

/**
 * 设置页的缓存占用分类。口径写在明处，不凑数：
 * - [playbackBytes]：流式播放本身没有磁盘媒体缓存，恒为 0；
 *   播放链接缓存只在内存里（[cachedUrlCount] 条），不占磁盘。
 * - [smartBytes]：智能离线缓存（常听歌本地文件，位置见
 *   [smartInFilesDir]）。它有自己的上限淘汰与清理入口（下载页
 *   智能缓存板块），通用清缓存不碰它，也不计入「可清理缓存
 *   合计」——单独展示、单独管理，合计只算通用可清理部分。
 * - [coverBytes]：通知栏封面缓存（cacheDir/artwork）+ Coil 图片磁盘缓存。
 * - [downloadBytes]：用户 SAF 下载目录里与任务对得上的文件真实大小。
 *   它不是缓存——清理缓存绝不碰它，删除走单独确认的入口。
 * - [otherBytes]：cacheDir + externalCacheDir 里除封面外的其余占用。
 */
data class CacheUsage(
    val playbackBytes: Long = 0L,
    val smartBytes: Long = 0L,
    /** 智能离线是否存应用专属空间（filesDir，系统清缓存不删） */
    val smartInFilesDir: Boolean = false,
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

/**
 * 缓存统计与统一清理。
 *
 * 清理的红线：
 * 1. **清缓存不清下载文件**——下载删除是单独入口、单独确认；
 * 2. 正在播放的封面保留（删了通知栏立刻没图）；
 * 3. 1 分钟内动过的文件跳过（可能正在写，删了会写出半截文件）；
 * 4. 只删 cacheDir / externalCacheDir 里的东西，filesDir（主题背景、
 *    崩溃日志、用户数据、存专属空间的智能离线）一概不碰；
 *    cacheDir 里的智能离线目录同样整目录保护。
 */
@Singleton
class CacheManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloads: DownloadRepository,
    private val imageLoaderHolder: ImageLoaderHolder,
    private val urlResolver: UrlResolver,
    private val artworkCache: ArtworkCache,
    private val player: MusicPlayer,
    private val offlineAudioCache: OfflineAudioCache,
) {

    /** 同步统计（文件遍历 + SAF 查询），调用方放 IO 线程 */
    fun usage(): CacheUsage {
        val downloadUsage = catching { downloads.downloadFilesUsage() }.getOrNull()
        val artworkBytes = artworkCache.sizeBytes()
        val coilBytes = imageLoaderHolder.diskCacheSizeBytes()
        // 智能离线位置以 store 为准（cacheDir/filesDir 二选一），
        // 统计认当前目录，不按固定路径猜
        val smartInFilesDir = offlineAudioCache.storeInFilesDir.value
        val smartBytes = dirSize(offlineAudioCache.currentDir())
        val cacheTotal = dirSize(context.cacheDir) + dirSize(context.externalCacheDir)
        // Coil 默认磁盘缓存在 cacheDir/image_cache，已含在 cacheTotal 里；
        // 智能离线在 filesDir 时不在 cacheTotal 内，不能再减一次；
        // other 减出负数说明口径对不上，钳到 0 不报假数
        val smartInCacheTotal = if (smartInFilesDir) 0L else smartBytes
        val other =
            (cacheTotal - artworkBytes - coilBytes - smartInCacheTotal).coerceAtLeast(0L)
        return CacheUsage(
            playbackBytes = 0L,
            smartBytes = smartBytes,
            smartInFilesDir = smartInFilesDir,
            coverBytes = artworkBytes + coilBytes,
            downloadBytes = downloadUsage?.bytes ?: 0L,
            otherBytes = other,
            cachedUrlCount = catching { urlResolver.size() }.getOrDefault(0),
            downloadFileCount = downloadUsage?.fileCount ?: 0,
            activeDownloadCount = downloadUsage?.activeCount ?: 0,
            finishedDownloadCount = downloadUsage?.finishedCount ?: 0,
        )
    }

    /**
     * 统一清缓存：播放链接缓存（内存）+ Coil 图片缓存 + 封面缓存
     * （保留当前曲封面）+ 其他 cacheDir 占用。**不删下载文件。**
     * 同步 IO，调用方放 IO 线程。
     */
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

    /**
     * 执行缓存上限：可清理缓存（封面+图片+其他，不含下载文件）超过
     * [limitMb] 时淘汰到上限以内，返回淘汰后占用字节。
     * 淘汰顺序：先删 cacheDir/externalCacheDir 里最旧的其他缓存文件，
     * 还超就整清 Coil 图片缓存与封面缓存（保留当前曲封面）。
     * Coil 的磁盘缓存是 DiskLruCache 管理的，逐文件外删会弄坏它的索引，
     * 所以图片缓存只整清、不逐个删。1 分钟内动过的文件不碰（可能在写）。
     * 同步 IO，调用方放 IO 线程。limitMb<=0 = 不限，直接返回当前占用。
     */
    fun enforceLimit(limitMb: Int): Long {
        if (limitMb <= 0) return usage().totalCacheBytes
        val limitBytes = limitMb.toLong() * 1024L * 1024L
        var total = usage().totalCacheBytes
        if (total <= limitBytes) return total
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
        for (file in candidates) {
            if (total <= limitBytes) break
            if (now - file.lastModified() < FRESH_FILE_MS) continue
            val size = file.length()
            if (catching { file.delete() }.getOrDefault(false)) total -= size
        }
        // 2) 还超：整清图片/封面缓存（保留当前曲封面）
        if (total > limitBytes) {
            catching { imageLoaderHolder.clear() }
            artworkCache.clearExcept(player.state.value.currentSong?.coverUrl)
        }
        return usage().totalCacheBytes
    }

    private fun collectFiles(dir: File?, keepTopLevel: Set<String>, out: MutableList<File>) {
        if (dir == null || !dir.isDirectory) return
        catching {
            dir.listFiles()?.forEach { child ->
                if (child.name in keepTopLevel) return@forEach
                if (child.isDirectory) {
                    child.walkTopDown().filter { it.isFile }.forEach { out += it }
                } else if (child.isFile) {
                    out += child
                }
            }
        }
    }

    /** 删除已完成下载文件（单独确认后才调用）；进行中的任务文件不受影响 */
    fun deleteFinishedDownloads(): Int = downloads.deleteFinishedFiles()

    private fun dirSize(dir: File?): Long {
        if (dir == null || !dir.isDirectory) return 0L
        return catching {
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
    }

    private fun clearDirContents(dir: File?, keepTopLevel: Set<String>) {
        if (dir == null || !dir.isDirectory) return
        val now = System.currentTimeMillis()
        catching {
            dir.listFiles()?.forEach { child ->
                if (child.name in keepTopLevel) return@forEach
                deleteRecursivelySkippingFresh(child, now)
            }
        }
    }

    /** 递归删除，但跳过 1 分钟内动过的文件（可能正在写）；目录删空了才删目录本身 */
    private fun deleteRecursivelySkippingFresh(file: File, now: Long) {
        if (file.isDirectory) {
            file.listFiles()?.forEach { deleteRecursivelySkippingFresh(it, now) }
            catching { file.delete() }
            return
        }
        if (now - file.lastModified() < FRESH_FILE_MS) return
        catching { file.delete() }
    }

    private companion object {
        /** Coil 2.x 默认磁盘缓存目录名（cacheDir/image_cache） */
        const val COIL_DIR = "image_cache"
        const val FRESH_FILE_MS = 60_000L
    }
}
