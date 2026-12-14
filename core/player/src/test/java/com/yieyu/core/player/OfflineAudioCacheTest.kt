package com.yieyu.core.player

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineAudioCacheTest {

    private fun tempDir(): File = Files.createTempDirectory("smart-cache-test").toFile()

    private fun song(id: String) = Song(id = id, title = "歌$id", artist = "歌手")

    private fun commitSong(
        cache: OfflineAudioCache,
        id: String,
        bytes: Int = 1024,
        nowMs: Long = 1000L,
    ) {
        val part = cache.partFileFor(song(id))
        part.parentFile?.mkdirs()
        part.writeBytes(ByteArray(bytes) { 1 })
        val entry = cache.commit(song(id), AudioQuality.HIGH, nowMs)
        assertTrue(entry != null)
    }

    @Test
    fun commit_registersEntryAndPersistsIndex() {
        val dir = tempDir()
        val cache = OfflineAudioCache.forDirectory(dir)
        commitSong(cache, "1", bytes = 2048)
        assertEquals(1, cache.entries.value.size)
        assertEquals(2048L, cache.totalBytes)
        assertTrue(cache.fileFor(cache.entries.value[0]).isFile)
        assertFalse(cache.partFileFor(song("1")).exists())

        // 新实例从索引恢复（进程重启后缓存还在）
        val restored = OfflineAudioCache.forDirectory(dir)
        assertEquals(1, restored.entries.value.size)
        assertEquals("歌1", restored.entries.value[0].song.title)
        assertEquals(AudioQuality.HIGH, restored.entries.value[0].quality)
    }

    @Test
    fun commit_withoutPartFile_registersNothing() {
        val cache = OfflineAudioCache.forDirectory(tempDir())
        assertNull(cache.commit(song("missing"), AudioQuality.HIGH, 1L))
        assertTrue(cache.entries.value.isEmpty())
    }

    @Test
    fun removeAndClear_deleteFiles() {
        val cache = OfflineAudioCache.forDirectory(tempDir())
        commitSong(cache, "1")
        commitSong(cache, "2")
        val first = cache.entries.value.first { it.song.id == "1" }
        assertEquals(1, cache.remove(listOf(first.identityKey)))
        assertFalse(cache.fileFor(first).exists())
        assertEquals(1, cache.entries.value.size)
        assertEquals(1, cache.clearAll())
        assertTrue(cache.entries.value.isEmpty())
        assertEquals(0L, cache.totalBytes)
    }

    @Test
    fun reconcile_dropsEntriesWhoseFileVanished() {
        val dir = tempDir()
        val cache = OfflineAudioCache.forDirectory(dir)
        commitSong(cache, "1")
        commitSong(cache, "2")
        // 模拟系统清缓存删掉一个文件
        cache.fileFor(cache.entries.value.first { it.song.id == "1" }).delete()
        val alive = cache.reconcile()
        assertEquals(listOf("2"), alive.map { it.song.id })
        // 索引已同步，重启也不会把假条目带回来
        assertEquals(1, OfflineAudioCache.forDirectory(dir).entries.value.size)
    }

    @Test
    fun entryForKey_matchesPlatformAndId() {
        val cache = OfflineAudioCache.forDirectory(tempDir())
        commitSong(cache, "123")
        assertTrue(cache.entryForKey(MusicPlatform.NETEASE.name, "123") != null)
        // 同 id 不同平台不是同一首
        assertNull(cache.entryForKey(MusicPlatform.QQ.name, "123"))
        assertNull(cache.entryForKey(MusicPlatform.NETEASE.name, "999"))
    }

    @Test
    fun fileName_isPathSafeForWeirdIds() {
        val name = OfflineAudioCache.fileNameFor("BILIBILI|../../etc/passwd")
        assertFalse(name.contains("/"))
        assertFalse(name.contains(".."))
        assertTrue(name.endsWith(".audio"))
    }

    // ------------------------------------------------------------ 租约

    @Test
    fun evictWhilePlaying_keepsFileUntilLeaseReleased() {
        val cache = OfflineAudioCache.forDirectory(tempDir())
        commitSong(cache, "1", bytes = 8192)
        val entry = cache.entries.value.single()
        val file = cache.fileFor(entry)
        // 播放命中离线文件时持有租约
        val lease = cache.acquire(song("1"))!!
        // 超上限淘汰到正在播的这首：索引先摘、文件不删（pending-delete）
        assertEquals(1, cache.remove(listOf(entry.identityKey)))
        assertTrue(cache.entries.value.isEmpty())
        assertTrue("播放中淘汰不能删文件", file.isFile)
        assertEquals(8192L, file.length())
        lease.close()
        assertFalse("租约归零后 pending-delete 必须落盘", file.exists())
    }

    @Test
    fun clearAll_keepsCurrentlyPlayingFile() {
        val cache = OfflineAudioCache.forDirectory(tempDir())
        commitSong(cache, "1")
        commitSong(cache, "2")
        val playing = cache.entries.value.first { it.song.id == "1" }
        val other = cache.entries.value.first { it.song.id == "2" }
        val lease = cache.acquire(song("1"))!!
        assertEquals(2, cache.clearAll())
        assertTrue(cache.entries.value.isEmpty())
        assertTrue("clear 不删当前播放", cache.fileFor(playing).isFile)
        assertFalse("没租约的照常删", cache.fileFor(other).exists())
        lease.close()
        assertFalse(cache.fileFor(playing).exists())
    }

    @Test
    fun acquire_missingEntry_returnsNull() {
        val cache = OfflineAudioCache.forDirectory(tempDir())
        assertNull(cache.acquire(song("nope")))
    }

    @Test
    fun recommittedWhilePendingDelete_newFileSurvivesRelease() {
        val cache = OfflineAudioCache.forDirectory(tempDir())
        commitSong(cache, "1", bytes = 1024)
        val lease = cache.acquire(song("1"))!!
        cache.remove(listOf(cache.entries.value.single().identityKey))
        // 同一首重新缓存（新一代文件同路径）：旧 pending 不能删它
        commitSong(cache, "1", bytes = 2048)
        lease.close()
        val entry = cache.entries.value.single()
        assertTrue(cache.fileFor(entry).isFile)
        assertEquals(2048L, cache.fileFor(entry).length())
    }

    // ------------------------------------------------------------ 迁移

    private fun twoRootCache(
        cacheRoot: File = tempDir(),
        filesRoot: File = tempDir(),
        storeInFilesDir: Boolean = false,
        persistLocation: (Boolean) -> Boolean = { true },
        fileCopier: (File, File) -> Unit = { from, to ->
            from.inputStream().use { input ->
                to.outputStream().use { output -> input.copyTo(output) }
            }
        },
        dirDeleter: (File) -> Boolean = { it.deleteRecursively() },
    ): OfflineAudioCache = OfflineAudioCache.forDirectories(
        cacheRoot = cacheRoot,
        filesRoot = filesRoot,
        storeInFilesDir = storeInFilesDir,
        persistLocation = persistLocation,
        fileCopier = fileCopier,
        dirDeleter = dirDeleter,
    )

    @Test
    fun migrateToFilesDir_copiesVerifiesSwitchesAndDeletesOld() {
        val cacheRoot = tempDir()
        val filesRoot = tempDir()
        var persisted: Boolean? = null
        val cache = twoRootCache(cacheRoot, filesRoot, persistLocation = {
            persisted = it
            true
        })
        commitSong(cache, "1", bytes = 8192)
        commitSong(cache, "2", bytes = 4096)
        val oldDir = cache.currentDir()

        val result = cache.migrateTo(storeInFilesDir = true)

        assertTrue(result.message, result.success)
        assertEquals(true, persisted)
        assertTrue(cache.storeInFilesDir.value)
        assertEquals(File(filesRoot, OfflineAudioCache.DIR_NAME), cache.currentDir())
        assertEquals(2, cache.entries.value.size)
        // 迁移后仍可播：索引条目指向的新目录文件真实存在且字节完整
        cache.entries.value.forEach { entry ->
            assertTrue(cache.fileFor(entry).isFile)
            assertEquals(entry.sizeBytes, cache.fileFor(entry).length())
        }
        assertFalse("旧目录租约归零后应删掉", oldDir.exists())
        // 重启口径：按新位置构造能读回同一份索引
        val restored = twoRootCache(cacheRoot, filesRoot, storeInFilesDir = true)
        assertEquals(2, restored.entries.value.size)
    }

    @Test
    fun migrateWhilePlaying_oldDirKeptUntilLeaseReleased() {
        val cache = twoRootCache()
        commitSong(cache, "1", bytes = 8192)
        val oldDir = cache.currentDir()
        val lease = cache.acquire(song("1"))!!

        val result = cache.migrateTo(storeInFilesDir = true)

        assertTrue(result.message, result.success)
        // 正在播的旧文件路径不能被抽掉；新目录已可播
        assertTrue(oldDir.isDirectory)
        assertTrue(cache.fileFor(cache.entries.value.single()).isFile)
        lease.close()
        assertFalse("旧租约归零后旧目录才删", oldDir.exists())
    }

    @Test
    fun migrateInterrupted_keepsOldDirPlayableAndFlagUnchanged() {
        var copies = 0
        val cache = twoRootCache(fileCopier = { from, to ->
            copies++
            if (copies == 2) throw java.io.IOException("模拟迁移中断")
            from.inputStream().use { input ->
                to.outputStream().use { output -> input.copyTo(output) }
            }
        })
        commitSong(cache, "1", bytes = 8192)
        commitSong(cache, "2", bytes = 4096)
        val oldDir = cache.currentDir()

        val result = cache.migrateTo(storeInFilesDir = true)

        assertFalse(result.success)
        assertFalse("失败不切换位置标记", cache.storeInFilesDir.value)
        assertEquals(oldDir, cache.currentDir())
        // 旧目录原样可播（回滚 = 没动过）
        assertEquals(2, cache.entries.value.size)
        cache.entries.value.forEach { entry ->
            assertTrue(cache.fileFor(entry).isFile)
            assertEquals(entry.sizeBytes, cache.fileFor(entry).length())
        }
    }

    @Test
    fun migrateWithCorruptIndexLine_migratesAliveEntries() {
        val cacheRoot = tempDir()
        val filesRoot = tempDir()
        val seed = twoRootCache(cacheRoot, filesRoot)
        commitSong(seed, "1", bytes = 8192)
        commitSong(seed, "2", bytes = 4096)
        // 索引坏一行：活条目照常迁移可播，坏行不拖垮整表
        val index = File(seed.currentDir(), "index.txt")
        index.appendText("\n坏行\t只有两列")
        val cache = twoRootCache(cacheRoot, filesRoot)
        assertEquals(2, cache.entries.value.size)

        val result = cache.migrateTo(storeInFilesDir = true)

        assertTrue(result.message, result.success)
        assertEquals(2, cache.entries.value.size)
        cache.entries.value.forEach { entry ->
            assertTrue(cache.fileFor(entry).isFile)
        }
    }

    @Test
    fun migrateTargetAlreadyHasStaleFiles_overwritesAndCleansOrphans() {
        val cacheRoot = tempDir()
        val filesRoot = tempDir()
        val cache = twoRootCache(cacheRoot, filesRoot)
        commitSong(cache, "1", bytes = 8192)
        // 目标已有上次残留：同名陈旧文件 + 无索引孤儿文件
        val targetDir = File(filesRoot, OfflineAudioCache.DIR_NAME).apply { mkdirs() }
        val staleName = OfflineAudioCache.fileNameFor(
            cache.entries.value.single().identityKey,
        )
        File(targetDir, staleName).writeBytes(ByteArray(16) { 9 })
        File(targetDir, "orphan.audio").writeBytes(ByteArray(16) { 9 })

        val result = cache.migrateTo(storeInFilesDir = true)

        assertTrue(result.message, result.success)
        val entry = cache.entries.value.single()
        assertEquals("同名文件必须被源字节覆盖校验", 8192L, cache.fileFor(entry).length())
        assertFalse("孤儿文件不该留在新目录冒充占用", File(targetDir, "orphan.audio").exists())
    }

    @Test
    fun migrateOldDirDeleteFails_stillPlayableAndRetryCleans() {
        var deleteAttempts = 0
        val cache = twoRootCache(dirDeleter = { dir ->
            deleteAttempts++
            if (deleteAttempts == 1) false else dir.deleteRecursively()
        })
        commitSong(cache, "1", bytes = 8192)
        val oldDir = cache.currentDir()

        val result = cache.migrateTo(storeInFilesDir = true)

        assertTrue(result.message, result.success)
        assertTrue("删旧目录失败时旧目录保留待重试", oldDir.isDirectory)
        // 新目录已是事实来源，照常可播
        assertTrue(cache.fileFor(cache.entries.value.single()).isFile)
        // 下一轮 reconcile 重试清理
        cache.reconcile()
        assertFalse(oldDir.exists())
    }

    @Test
    fun migrateToSameLocation_isNoOpSuccess() {
        val cache = twoRootCache()
        commitSong(cache, "1")
        val result = cache.migrateTo(storeInFilesDir = false)
        assertTrue(result.success)
        assertTrue(cache.fileFor(cache.entries.value.single()).isFile)
    }

    @Test
    fun migratePersistFails_keepsOldLocation() {
        val cache = twoRootCache(persistLocation = { false })
        commitSong(cache, "1", bytes = 8192)
        val oldDir = cache.currentDir()
        val result = cache.migrateTo(storeInFilesDir = true)
        assertFalse(result.success)
        assertFalse(cache.storeInFilesDir.value)
        assertEquals(oldDir, cache.currentDir())
        assertTrue(cache.fileFor(cache.entries.value.single()).isFile)
    }
}
