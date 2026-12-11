package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 解析通道顺序的持久化往返与本地歌曲短路判定：顺序读脏了也不能丢通道
 * （丢了就永远轮不到那个通道），本地 id 识别错了会把 content Uri 送去联网解析。
 */
class ResolvePriorityTest {

    @Test
    fun parseOrder_nullOrBlankGivesDefaultOrder() {
        val expected = listOf(
            ResolveChannel.DIRECT, ResolveChannel.GATEWAY, ResolveChannel.CUSTOM,
        )
        assertEquals(expected, ResolveChannel.parseOrder(null))
        assertEquals(expected, ResolveChannel.parseOrder(""))
        assertEquals(expected, ResolveChannel.parseOrder("  , ,"))
    }

    @Test
    fun parseOrder_keepsUserOrderAndAppendsMissing() {
        assertEquals(
            listOf(ResolveChannel.CUSTOM, ResolveChannel.DIRECT, ResolveChannel.GATEWAY),
            ResolveChannel.parseOrder("CUSTOM,DIRECT"),
        )
        assertEquals(
            listOf(ResolveChannel.GATEWAY, ResolveChannel.DIRECT, ResolveChannel.CUSTOM),
            ResolveChannel.parseOrder(" GATEWAY "),
        )
    }

    @Test
    fun parseOrder_dedupesAndIgnoresUnknownNames() {
        // 旧版本写下的未知通道名 / 重复项 / 大小写错误：忽略并补齐，不崩、不丢通道
        assertEquals(
            listOf(ResolveChannel.CUSTOM, ResolveChannel.DIRECT, ResolveChannel.GATEWAY),
            ResolveChannel.parseOrder("CUSTOM,CUSTOM,LEGACY,custom"),
        )
    }

    @Test
    fun parseOrder_alwaysCompletePermutation() {
        for (raw in listOf(null, "", "DIRECT", "CUSTOM,GATEWAY,DIRECT", "垃圾")) {
            val order = ResolveChannel.parseOrder(raw)
            assertEquals(ResolveChannel.entries.toSet(), order.toSet())
            assertEquals(ResolveChannel.entries.size, order.size)
        }
    }

    @Test
    fun fromName_exactOnly() {
        assertEquals(ResolveChannel.DIRECT, ResolveChannel.fromName("DIRECT"))
        assertNull(ResolveChannel.fromName("direct"))
        assertNull(ResolveChannel.fromName(null))
        assertNull(ResolveChannel.fromName(""))
    }

    @Test
    fun localFile_prefixDetectionAndUriExtraction() {
        val local = Song(
            id = "local:content://com.android.externalstorage.documents/tree/primary%3AMusic",
            title = "本地歌", artist = "歌手",
        )
        assertTrue(local.isLocalFile())
        assertEquals(
            "content://com.android.externalstorage.documents/tree/primary%3AMusic",
            local.localUriString(),
        )
        val online = Song(id = "12345", title = "在线歌", artist = "歌手")
        assertFalse(online.isLocalFile())
        assertNull(online.localUriString())
    }

    @Test
    fun localFile_blankUriIsNotPlayable() {
        // 只有前缀没有 Uri（脏数据）：识别为本地但拿不到地址，调用方据此报错而不是联网
        val broken = Song(id = "local:", title = "坏数据", artist = "歌手")
        assertTrue(broken.isLocalFile())
        assertNull(broken.localUriString())
        val spaces = Song(id = "local:   ", title = "坏数据", artist = "歌手")
        assertNull(spaces.localUriString())
    }
}
