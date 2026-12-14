package com.yieyu.core.player

import android.content.Context
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.SmartCacheEntry
import com.yieyu.core.domain.model.SmartCacheIndexCodec
import com.yieyu.core.domain.model.Song
import com.yieyu.core.player.cache.CacheLeases
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 智能离线缓存的文件存储：一首一个文件，索引（歌曲快照/音质/
 * 大小/时间）存同目录 index.txt。位置二选一：cacheDir/[DIR_NAME]
 * （默认，系统清缓存可删）或 filesDir/[DIR_NAME]（应用专属空间，
 * 系统不清）。位置真值只在本类：持久化标记 + [storeInFilesDir]
 * 同步切换，设置层只是镜像，迁移成功前开关不翻。
 *
 * 为什么放 core:player：播放解析（UrlResolver）要同步查它
 * （DataSource 线程只查缓存不联网），下载引擎在 app 层写它。
 * 通用「清缓存」必须保护这个目录（见 CacheManager），它有自己的
 * 上限淘汰与清理入口（下载页智能缓存板块）。
 *
 * 租约：播放当前曲持有 [acquire] 租约时，淘汰/删除/清空只摘
 * 索引、文件挂 pending-delete，租约归零才删——正在播的文件
 * 不被抽掉。租约键带目录作用域，迁移后新位置的同名条目与
 * 旧目录删除令互不干扰。
 *
 * 迁移（[migrateTo]）：复制到目标目录临时名 → 校验每文件大小
 * 与目标索引 → 原子改名落位 → 持久化位置标记 → 切换当前目录
 * → 旧目录等旧租约归零后删。任一步失败保留旧目录为事实来源
 * （回滚 = 没切换），目标残留不被引用、下次迁移覆盖清理。
 * 旧目录删除失败进待重试表，[reconcile] 时再删，不堵播放。
 *
 * 线程：读（entryFor/fileFor/acquire）不堵——当前目录 volatile
 * 快照 + 索引 StateFlow；写（commit/remove/clear/reconcile/
 * 迁移）串行在 writeLock，迁移复制期间写操作排队、读照常走
 * 旧目录。索引内存态是唯一事实来源，写操作同步落盘。
 */
@Singleton
class OfflineAudioCache private constructor(
    private val cacheRoot: File,
    private val filesRoot: File,
    initialStoreInFilesDir: Boolean,
    private val persistLocation: (Boolean) -> Boolean,
    private val fileCopier: (File, File) -> Unit,
    private val dirDeleter: (File) -> Boolean,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        cacheRoot = context.cacheDir,
        filesRoot = context.filesDir,
        initialStoreInFilesDir = context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_STORE_IN_FILES_DIR, false),
        persistLocation = { inFilesDir ->
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_STORE_IN_FILES_DIR, inFilesDir).commit()
        },
        fileCopier = ::copyFileBytes,
        dirDeleter = { it.deleteRecursively() },
    )

    /** 迁移结果：失败时 message 说明原因且旧位置原样可播 */
    data class MigrationResult(val success: Boolean, val message: String)

    private val leases = CacheLeases()
    private val writeLock = ReentrantLock()

    private val _storeInFilesDir = MutableStateFlow(initialStoreInFilesDir)

    /** 当前是否存应用专属空间（filesDir）；迁移成功才翻转 */
    val storeInFilesDir: StateFlow<Boolean> = _storeInFilesDir.asStateFlow()

    @Volatile
    private var currentDirFile: File = dirFor(initialStoreInFilesDir)

    /** 旧目录删除失败待重试（reconcile 时再删；不影响新目录播放） */
    private val pendingOldDirs = mutableListOf<File>()

    private val _entries = MutableStateFlow<List<SmartCacheEntry>>(emptyList())
    val entries: StateFlow<List<SmartCacheEntry>> = _entries.asStateFlow()

    init {
        synchronized(this) {
            _entries.value = loadIndexLocked()
        }
    }

    /** 总占用字节（索引口径，与列表展示一致） */
    val totalBytes: Long get() = _entries.value.sumOf { it.sizeBytes }

    /** 当前存储目录（统计口径与清理保护都认它，不猜位置） */
    fun currentDir(): File = currentDirFile

    private fun dirFor(inFilesDir: Boolean): File =
        File(if (inFilesDir) filesRoot else cacheRoot, DIR_NAME)

    private val indexFile: File get() = File(currentDirFile, INDEX_NAME)

    @Synchronized
    fun entryFor(song: Song): SmartCacheEntry? =
        _entries.value.firstOrNull { it.identityKey == "${song.source.name}|${song.id}" }

    /** 按身份键查（UrlResolver 的 peek 只有键字符串时用） */
    @Synchronized
    fun entryForKey(sourceName: String, songId: String): SmartCacheEntry? =
        _entries.value.firstOrNull { it.identityKey == "$sourceName|$songId" }

    /** 条目对应的文件（可能已被系统清掉，调用方查 exists） */
    fun fileFor(entry: SmartCacheEntry): File =
        File(currentDirFile, fileNameFor(entry.identityKey))

    /** 引擎下载用的临时文件（写完改名成正式文件才登记） */
    fun partFileFor(song: Song): File =
        File(currentDirFile, fileNameFor("${song.source.name}|${song.id}") + PART_SUFFIX)

    /**
     * 播放当前曲持有租约：条目存在且文件在才给。持有期间
     * 淘汰/删除/清空不删文件（pending-delete），切歌/stop 时
     * close。与迁移切换同锁：租约要么落在旧目录（旧目录删除
     * 等它归零），要么落在新目录，不存在中间态。
     */
    fun acquire(song: Song): CacheLeases.Lease? = synchronized(this) {
        val entry = entryFor(song) ?: return@synchronized null
        val dir = currentDirFile
        if (!File(dir, fileNameFor(entry.identityKey)).isFile) {
            null
        } else {
            leases.acquire(leaseKey(dir, entry.identityKey))
        }
    }

    /**
     * 登记一首已完整下载的歌：把 .part 改名为正式文件并写索引。
     * 改名失败返回 false（调用方删 .part 并如实报错），不登记假条目。
     * 同键新一代落盘作废旧 pending-delete，旧删除令不删新文件。
     */
    fun commit(song: Song, quality: AudioQuality, nowMs: Long): SmartCacheEntry? =
        mutate {
            val dir = currentDirFile
            dir.mkdirs()
            val part = partFileFor(song)
            if (!part.isFile || part.length() <= 0L) return@mutate null
            val target = File(dir, fileNameFor("${song.source.name}|${song.id}"))
            if (!moveReplacing(part, target)) return@mutate null
            val entry = SmartCacheEntry(
                song = song,
                quality = quality,
                sizeBytes = target.length(),
                cachedAtMs = nowMs,
                lastUsedAtMs = nowMs,
            )
            leases.cancelPending(leaseKey(dir, entry.identityKey))
            _entries.value = listOf(entry) +
                _entries.value.filterNot { it.identityKey == entry.identityKey }
            persistLocked()
            entry
        }

    /** 刷新最近使用时间（常听确认/播放命中时），淘汰排序据此 */
    fun touch(identityKeys: Collection<String>, nowMs: Long) {
        if (identityKeys.isEmpty()) return
        mutate {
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
    }

    /**
     * 删除条目（用户删/超上限淘汰共用）：索引立即摘除，被租约
     * 持有的文件挂 pending-delete、归零才删。返回摘除条数。
     */
    fun remove(identityKeys: Collection<String>): Int = mutate {
        val dir = currentDirFile
        val keys = identityKeys.toSet()
        val victims = _entries.value.filter { it.identityKey in keys }
        if (victims.isEmpty()) return@mutate 0
        victims.forEach { entry -> deleteEntryFilesWhenUnleased(dir, entry) }
        _entries.value = _entries.value.filterNot { it.identityKey in keys }
        persistLocked()
        victims.size
    }

    /**
     * 清空全部智能缓存：索引先落空（崩溃不复活），文件逐个走
     * 租约删除——当前播放那首保留到租约归零。返回摘除条数。
     */
    fun clearAll(): Int = mutate {
        val dir = currentDirFile
        val victims = _entries.value
        _entries.value = emptyList()
        persistLocked()
        victims.forEach { entry -> deleteEntryFilesWhenUnleased(dir, entry) }
        // 目录里其余残留（孤儿/.part）一并清，租约中的条目文件除外
        val leasedNames = victims
            .filter { leases.isLeased(leaseKey(dir, it.identityKey)) }
            .map { fileNameFor(it.identityKey) }
            .toSet()
        runCatching {
            dir.listFiles()?.forEach { file ->
                if (file.name != INDEX_NAME && file.name !in leasedNames) {
                    file.delete()
                }
            }
        }
        victims.size
    }

    /**
     * 校准索引与真实文件：文件被系统/用户清掉的条目移除，
     * 大小以真实文件为准。引擎每轮开始前调一次，列表不报假数。
     * 顺带重试迁移后没删掉的旧目录。
     */
    fun reconcile(): List<SmartCacheEntry> = mutate {
        retryPendingOldDirsLocked()
        reconcileLocked()
    }

    /**
     * 迁移到目标位置。复制→校验→持久化标记→原子切换→旧目录
     * 租约归零后删；失败保留旧目录可播、位置标记不翻。
     * 同步 IO（可能复制数百 MB），调用方放 IO 线程。
     */
    fun migrateTo(storeInFilesDir: Boolean): MigrationResult = writeLock.withLock {
        if (storeInFilesDir == _storeInFilesDir.value) {
            return@withLock MigrationResult(true, "智能缓存已在所选位置")
        }
        val sourceDir = currentDirFile
        val targetDir = dirFor(storeInFilesDir)
        val snapshot = synchronized(this) { reconcileLocked() }
        try {
            targetDir.mkdirs()
            check(targetDir.isDirectory) { "目标目录建不出来" }
            snapshot.forEach { entry ->
                val name = fileNameFor(entry.identityKey)
                val source = File(sourceDir, name)
                check(source.isFile && source.length() == entry.sizeBytes) {
                    "源文件与索引对不上：${entry.song.title}"
                }
                val tmp = File(targetDir, name + MIGRATING_SUFFIX)
                fileCopier(source, tmp)
                check(tmp.isFile && tmp.length() == entry.sizeBytes) {
                    "复制校验失败：${entry.song.title}"
                }
                check(moveReplacing(tmp, File(targetDir, name))) {
                    "目标落位失败：${entry.song.title}"
                }
            }
            // 索引最后落：目标目录在索引就位前不被任何人引用
            val indexTmp = File(targetDir, INDEX_NAME + MIGRATING_SUFFIX)
            indexTmp.writeText(SmartCacheIndexCodec.encode(snapshot), Charsets.UTF_8)
            check(moveReplacing(indexTmp, File(targetDir, INDEX_NAME))) {
                "目标索引落位失败"
            }
            // 校验目标索引与源快照一致（身份+大小），对不上不切换
            val verified = SmartCacheIndexCodec.decode(
                File(targetDir, INDEX_NAME).readText(Charsets.UTF_8),
            ).associate { it.identityKey to it.sizeBytes }
            check(verified == snapshot.associate { it.identityKey to it.sizeBytes }) {
                "目标索引校验不一致"
            }
            cleanTargetOrphans(targetDir, snapshot)
            // 持久化标记与切换同锁：崩溃后重启按标记读到的必是
            // 已校验完整的目标；标记写不进就不切换，旧目录继续播
            synchronized(this) {
                check(persistLocation(storeInFilesDir)) { "位置标记保存失败" }
                _storeInFilesDir.value = storeInFilesDir
                currentDirFile = targetDir
                // 已切换成功：旧目录清理出任何问题都不许把结果
                // 谎报成迁移失败，删不掉进待重试表即可
                runCatching {
                    scheduleOldDirCleanup(
                        sourceDir,
                        snapshot.map { leaseKey(sourceDir, it.identityKey) }.toSet(),
                    )
                }
            }
            MigrationResult(
                true,
                if (storeInFilesDir) {
                    "智能缓存已迁移到应用专属空间（${snapshot.size} 首）"
                } else {
                    "智能缓存已迁移回缓存目录（${snapshot.size} 首）"
                },
            )
        } catch (e: Exception) {
            // 中断/校验失败：清掉半截临时文件，旧目录原样保留可播
            runCatching {
                targetDir.listFiles()
                    ?.filter { it.name.endsWith(MIGRATING_SUFFIX) }
                    ?.forEach { it.delete() }
            }
            MigrationResult(
                false,
                "智能缓存迁移失败，已保留原位置可继续播放：${e.message ?: "未知错误"}",
            )
        }
    }

    // ---------------------------------------------------------------- 内部

    private fun leaseKey(dir: File, identityKey: String): String =
        "${dir.absolutePath}|$identityKey"

    private fun deleteEntryFilesWhenUnleased(dir: File, entry: SmartCacheEntry) {
        val file = File(dir, fileNameFor(entry.identityKey))
        val part = File(dir, fileNameFor(entry.identityKey) + PART_SUFFIX)
        leases.deleteWhenUnleased(leaseKey(dir, entry.identityKey)) {
            runCatching { file.delete() }
            runCatching { part.delete() }
        }
    }

    /** 旧目录等旧租约全部归零后删；删失败进待重试表 */
    private fun scheduleOldDirCleanup(oldDir: File, oldKeys: Set<String>) {
        leases.runWhenUnleased(oldKeys) {
            if (!dirDeleter(oldDir) && oldDir.exists()) {
                synchronized(this) {
                    if (oldDir !in pendingOldDirs) pendingOldDirs += oldDir
                }
            }
        }
    }

    private fun retryPendingOldDirsLocked() {
        val iterator = pendingOldDirs.iterator()
        while (iterator.hasNext()) {
            val dir = iterator.next()
            if (dirDeleter(dir) || !dir.exists()) iterator.remove()
        }
    }

    /** 目标目录里不在新索引内的残留（陈旧同名已覆盖，孤儿清掉不冒充占用） */
    private fun cleanTargetOrphans(targetDir: File, snapshot: List<SmartCacheEntry>) {
        val keep = snapshot.map { fileNameFor(it.identityKey) }.toSet() + INDEX_NAME
        runCatching {
            targetDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name !in keep) file.delete()
            }
        }
    }

    /** 写操作串行入口：writeLock 排队 + synchronized 护索引态 */
    private fun <T> mutate(block: () -> T): T =
        writeLock.withLock { synchronized(this) { block() } }

    private fun reconcileLocked(): List<SmartCacheEntry> {
        val dir = currentDirFile
        val alive = _entries.value.mapNotNull { entry ->
            val file = File(dir, fileNameFor(entry.identityKey))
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
        val dir = currentDirFile
        val text = runCatching {
            if (indexFile.isFile) indexFile.readText(Charsets.UTF_8) else ""
        }.getOrDefault("")
        if (text.isBlank()) return emptyList()
        // 索引里有、文件不在的条目直接丢（系统清缓存后不报假占用）；
        // 坏行由编解码跳过，活条目照常可用
        return SmartCacheIndexCodec.decode(text).filter { entry ->
            val file = File(dir, fileNameFor(entry.identityKey))
            file.isFile && file.length() > 0L
        }.map { entry ->
            entry.copy(sizeBytes = File(dir, fileNameFor(entry.identityKey)).length())
        }
    }

    private fun persistLocked() {
        runCatching {
            val dir = currentDirFile
            dir.mkdirs()
            val tmp = File(dir, "$INDEX_NAME.tmp")
            tmp.writeText(SmartCacheIndexCodec.encode(_entries.value), Charsets.UTF_8)
            if (!moveReplacing(tmp, indexFile)) {
                indexFile.writeText(
                    SmartCacheIndexCodec.encode(_entries.value),
                    Charsets.UTF_8,
                )
                tmp.delete()
            }
        }
    }

    companion object {
        /** cacheDir/filesDir 下的子目录名；CacheManager 清理时必须保护它 */
        const val DIR_NAME = "smart_audio_cache"
        private const val INDEX_NAME = "index.txt"
        private const val PART_SUFFIX = ".part"
        private const val MIGRATING_SUFFIX = ".migrating"
        private const val PREFS_NAME = "smart_cache"
        private const val KEY_STORE_IN_FILES_DIR = "store_in_files_dir"

        /** 身份键 → 文件名（SHA-256 前 32 hex，id 含任意字符也不怕路径穿越） */
        fun fileNameFor(identityKey: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(identityKey.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(32) + ".audio"
        }

        /** 原子替换落位：没有 delete-then-rename 的文件短暂不存在窗口 */
        private fun moveReplacing(from: File, to: File): Boolean = runCatching {
            Files.move(
                from.toPath(),
                to.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            true
        }.getOrElse {
            if (to.exists()) to.delete()
            from.renameTo(to)
        }

        private fun copyFileBytes(from: File, to: File) {
            from.inputStream().use { input ->
                to.outputStream().use { output -> input.copyTo(output) }
            }
        }

        /** 单测/工具用：单目录构造（不走 Hilt，位置固定在该目录下） */
        internal fun forDirectory(dir: File): OfflineAudioCache = OfflineAudioCache(
            cacheRoot = dir,
            filesRoot = dir,
            initialStoreInFilesDir = false,
            persistLocation = { true },
            fileCopier = ::copyFileBytes,
            dirDeleter = { it.deleteRecursively() },
        )

        /** 单测用：双根目录构造，迁移的复制/删除/持久化可注入故障 */
        internal fun forDirectories(
            cacheRoot: File,
            filesRoot: File,
            storeInFilesDir: Boolean = false,
            persistLocation: (Boolean) -> Boolean = { true },
            fileCopier: (File, File) -> Unit = ::copyFileBytes,
            dirDeleter: (File) -> Boolean = { it.deleteRecursively() },
        ): OfflineAudioCache = OfflineAudioCache(
            cacheRoot = cacheRoot,
            filesRoot = filesRoot,
            initialStoreInFilesDir = storeInFilesDir,
            persistLocation = persistLocation,
            fileCopier = fileCopier,
            dirDeleter = dirDeleter,
        )
    }
}
