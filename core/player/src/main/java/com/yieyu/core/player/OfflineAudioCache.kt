package com.yieyu.core.player

import android.content.Context
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.SmartCacheEntry
import com.yieyu.core.domain.model.SmartCacheIndexCodec
import com.yieyu.core.domain.model.Song
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 智能离线缓存的文件存储：cacheDir/[DIR_NAME] 下一首一个文件，
 * 索引（歌曲快照/音质/大小/时间）存同目录 index.txt。 */
@Singleton
class OfflineAudioCache private constructor(
    private val dir: File,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        File(context.cacheDir, DIR_NAME),
    )

    private val indexFile: File get() = File(dir, INDEX_NAME)

    private val _entries = MutableStateFlow<List<SmartCacheEntry>>(emptyList())
    val entries: StateFlow<List<SmartCacheEntry>> = _entries.asStateFlow()

    init {
        synchronized(this) {
            _entries.value = loadIndexLocked()
        }
    }

    /** 总占用字节（索引口径，与列表展示一致） */
    val totalBytes: Long get() = _entries.value.sumOf { it.sizeBytes }

    @Synchronized
    fun entryFor(song: Song): SmartCacheEntry? =
        _entries.value.firstOrNull { it.identityKey == "${song.source.name}|${song.id}" }

    /** 按身份键查（UrlResolver 的 peek 只有键字符串时用） */
    @Synchronized
    fun entryForKey(sourceName: String, songId: String): SmartCacheEntry? =
        _entries.value.firstOrNull { it.identityKey == "$sourceName|$songId" }

    /** 条目对应的文件（可能已被系统清掉，调用方查 exists） */
    fun fileFor(entry: SmartCacheEntry): File = File(dir, fileNameFor(entry.identityKey))

    /** 引擎下载用的临时文件（写完改名成正式文件才登记） */
    fun partFileFor(song: Song): File =
        File(dir, fileNameFor("${song.source.name}|${song.id}") + PART_SUFFIX)

    /** 登记一首已完整下载的歌：把 .part 改名为正式文件并写索引。改名失败返回 null 且保留 .part（
     * 下轮续传确认完整后重试登记），不登记假条目。 */
    @Synchronized
    fun commit(song: Song, quality: AudioQuality, nowMs: Long): SmartCacheEntry? {
        dir.mkdirs()
        val part = partFileFor(song)
        if (!part.isFile || part.length() <= 0L) return null
        val target = File(dir, fileNameFor("${song.source.name}|${song.id}"))
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) return null
        val entry = SmartCacheEntry(
            song = song,
            quality = quality,
            sizeBytes = target.length(),
            cachedAtMs = nowMs,
            lastUsedAtMs = nowMs,
        )
        _entries.value = listOf(entry) +
            _entries.value.filterNot { it.identityKey == entry.identityKey }
        persistLocked()
        return entry
    }

    /** 刷新最近使用时间（常听确认/播放命中时），淘汰排序据此 */
    @Synchronized
    fun touch(identityKeys: Collection<String>, nowMs: Long) {
        if (identityKeys.isEmpty()) return
        val keys = identityKeys.toSet()
        var changed = false
        _entries.value = _entries.value.map { entry ->
            if (entry.identityKey in keys && entry.lastUsedAtMs < nowMs) {
                changed = true
                entry.copy(lastUsedAtMs = nowMs)
            } else {
                entry
            }
        }
        if (changed) persistLocked()
    }

    /** 删除条目与文件，返回实际删除数 */
    @Synchronized
    fun remove(identityKeys: Collection<String>): Int {
        val keys = identityKeys.toSet()
        val victims = _entries.value.filter { it.identityKey in keys }
        if (victims.isEmpty()) return 0
        victims.forEach { entry ->
            runCatching { fileFor(entry).delete() }
            runCatching { File(dir, fileNameFor(entry.identityKey) + PART_SUFFIX).delete() }
            runCatching {
                File(dir, fileNameFor(entry.identityKey) + PART_SUFFIX + META_SUFFIX).delete()
            }
        }
        _entries.value = _entries.value.filterNot { it.identityKey in keys }
        persistLocked()
        return victims.size
    }

    /** 清空全部智能缓存（文件+索引），返回删除条数 */
    @Synchronized
    fun clearAll(): Int {
        val count = _entries.value.size
        runCatching {
            dir.listFiles()?.forEach { it.delete() }
        }
        _entries.value = emptyList()
        persistLocked()
        return count
    }

    /** 校准索引与真实文件：文件被系统/用户清掉的条目移除，大小以真实文件为准。引擎每轮开始前调一次，列表不报假数。 */
    @Synchronized
    fun reconcile(): List<SmartCacheEntry> {
        val alive = _entries.value.mapNotNull { entry ->
            val file = fileFor(entry)
            if (file.isFile && file.length() > 0L) {
                entry.copy(sizeBytes = file.length())
            } else {
                null
            }
        }
        if (alive != _entries.value) {
            _entries.value = alive
            persistLocked()
        }
        return alive
    }

    private fun loadIndexLocked(): List<SmartCacheEntry> {
        val text = runCatching {
            if (indexFile.isFile) indexFile.readText(Charsets.UTF_8) else ""
        }.getOrDefault("")
        if (text.isBlank()) return emptyList()
        // 索引里有、文件不在的条目直接丢（系统清缓存后不报假占用）
        return SmartCacheIndexCodec.decode(text).filter { entry ->
            val file = fileFor(entry)
            file.isFile && file.length() > 0L
        }.map { entry -> entry.copy(sizeBytes = fileFor(entry).length()) }
    }

    private fun persistLocked() {
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, "$INDEX_NAME.tmp")
            tmp.writeText(SmartCacheIndexCodec.encode(_entries.value), Charsets.UTF_8)
            if (!tmp.renameTo(indexFile)) {
                indexFile.writeText(
                    SmartCacheIndexCodec.encode(_entries.value),
                    Charsets.UTF_8,
                )
                tmp.delete()
            }
        }
    }

    companion object {
        /** cacheDir 下的子目录名；CacheManager 清理时必须保护它 */
        const val DIR_NAME = "smart_audio_cache"
        private const val INDEX_NAME = "index.txt"
        private const val PART_SUFFIX = ".part"
        private const val META_SUFFIX = ".meta"

        /** 身份键 → 文件名（SHA-256 前 32 hex，id 含任意字符也不怕路径穿越） */
        fun fileNameFor(identityKey: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(identityKey.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(32) + ".audio"
        }

        /** 单测/工具用：指定目录构造（不走 Hilt） */
        internal fun forDirectory(dir: File): OfflineAudioCache = OfflineAudioCache(dir)
    }
}
