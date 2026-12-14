package com.yieyu.core.player.cache

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 缓存租约契约：真实临时文件上验证——租约持有期间删除必须延后，
 * 归零后 pending-delete 必须真的落到文件上，计数永不为负。
 */
class CacheLeasesTest {

    private fun tempFile(bytes: Int = 4096): File {
        val dir = Files.createTempDirectory("cache-lease-test").toFile()
        return File(dir, "entry.bin").apply {
            writeBytes(ByteArray(bytes) { (it % 251).toByte() })
        }
    }

    @Test
    fun deleteWhileLeased_defersUntilLastRelease() {
        val file = tempFile()
        val leases = CacheLeases()
        val first = leases.acquire("k")
        val second = leases.acquire("k")
        assertEquals(2, leases.count("k"))
        assertTrue(leases.isLeased("k"))

        // 播放中淘汰：不删，挂 pending
        assertFalse(leases.deleteWhenUnleased("k") { file.delete() })
        assertTrue(file.isFile)
        assertEquals(4096L, file.length())

        first.close()
        assertEquals(1, leases.count("k"))
        assertTrue("还有一份租约，文件必须还在", file.isFile)

        second.close()
        assertEquals(0, leases.count("k"))
        assertFalse("租约归零后 pending-delete 必须执行", file.exists())
    }

    @Test
    fun deleteWhenUnleased_runsImmediately() {
        val file = tempFile()
        val leases = CacheLeases()
        assertTrue(leases.deleteWhenUnleased("free") { file.delete() })
        assertFalse(file.exists())
    }

    @Test
    fun doubleClose_neverDrivesCountNegative() {
        val leases = CacheLeases()
        val lease = leases.acquire("k")
        lease.close()
        lease.close()
        lease.close()
        assertEquals(0, leases.count("k"))
        assertFalse(leases.isLeased("k"))
        // 关过头的租约不能把后来者的计数吃掉
        val next = leases.acquire("k")
        lease.close()
        assertEquals(1, leases.count("k"))
        next.close()
        assertEquals(0, leases.count("k"))
    }

    @Test
    fun reacquire_cancelsPendingDelete() {
        val file = tempFile()
        val leases = CacheLeases()
        val playing = leases.acquire("k")
        assertFalse(leases.deleteWhenUnleased("k") { file.delete() })
        // 还没释放就被重新用上（重播/重新展示）：pending 必须作废，
        // 否则归零时把正在用的新一代文件删掉
        val replay = leases.acquire("k")
        playing.close()
        replay.close()
        assertTrue(file.isFile)
        assertEquals(4096L, file.length())
    }

    @Test
    fun cancelPending_protectsRecommittedFile() {
        val file = tempFile()
        val leases = CacheLeases()
        val playing = leases.acquire("k")
        assertFalse(leases.deleteWhenUnleased("k") { file.delete() })
        // 同键重新落盘（音质升级重缓存）：旧 pending 不能删新文件
        leases.cancelPending("k")
        playing.close()
        assertTrue(file.isFile)
    }

    @Test
    fun runWhenUnleased_waitsForEveryKey() {
        val dir = Files.createTempDirectory("cache-lease-dir").toFile()
        File(dir, "a.bin").writeBytes(ByteArray(1024) { 1 })
        File(dir, "b.bin").writeBytes(ByteArray(1024) { 2 })
        val leases = CacheLeases()
        val leaseA = leases.acquire("old|a")
        val leaseB = leases.acquire("old|b")
        // 迁移后删旧目录：任一旧租约还在都不能删
        assertFalse(
            leases.runWhenUnleased(setOf("old|a", "old|b")) { dir.deleteRecursively() },
        )
        leaseA.close()
        assertTrue(dir.isDirectory)
        leaseB.close()
        assertFalse(dir.exists())
    }

    @Test
    fun runWhenUnleased_noLeases_runsNow() {
        var ran = false
        val leases = CacheLeases()
        assertTrue(leases.runWhenUnleased(setOf("x", "y")) { ran = true })
        assertTrue(ran)
    }

    @Test
    fun keysAreIndependent() {
        val fileA = tempFile()
        val fileB = tempFile()
        val leases = CacheLeases()
        val leaseA = leases.acquire("a")
        assertTrue(leases.deleteWhenUnleased("b") { fileB.delete() })
        assertFalse(fileB.exists())
        assertTrue(fileA.isFile)
        leaseA.close()
    }
}
