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
}
