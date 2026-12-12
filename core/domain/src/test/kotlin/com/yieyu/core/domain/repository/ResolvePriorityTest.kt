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
    fun plan_defaultOrderKeepsGatewaySerialFirst() {
        // 默认序旧路不回归：网关先串行走，直连/自定义只作竞速兜底
        val plan = ResolvePlan.of(ResolveChannel.DEFAULT_ORDER, emptySet())
        assertEquals(emptyList<ResolveChannel>(), plan.beforeGateway)
        assertTrue(plan.gatewayEnabled)
        assertEquals(
            listOf(ResolveChannel.DIRECT, ResolveChannel.CUSTOM),
            plan.afterGateway,
        )
        // 默认序下关掉自定义：仍是网关优先、直连兜底
        val noCustom = ResolvePlan.of(
            ResolveChannel.DEFAULT_ORDER, setOf(ResolveChannel.CUSTOM),
        )
        assertEquals(emptyList<ResolveChannel>(), noCustom.beforeGateway)
        assertEquals(listOf(ResolveChannel.DIRECT), noCustom.afterGateway)
    }

    @Test
    fun plan_customFirstRunsBeforeGateway() {
        // 用户把自定义排第一：先走脚本，网关只作后备，直连最后
        val plan = ResolvePlan.of(
            listOf(
                ResolveChannel.CUSTOM, ResolveChannel.GATEWAY, ResolveChannel.DIRECT,
            ),
            emptySet(),
        )
        assertEquals(listOf(ResolveChannel.CUSTOM), plan.beforeGateway)
        assertTrue(plan.gatewayEnabled)
        assertEquals(listOf(ResolveChannel.DIRECT), plan.afterGateway)
        // 自定义+直连都排网关前：两者先竞速（序即优先级），全败才网关
        val both = ResolvePlan.of(
            listOf(
                ResolveChannel.CUSTOM, ResolveChannel.DIRECT, ResolveChannel.GATEWAY,
            ),
            emptySet(),
        )
        assertEquals(
            listOf(ResolveChannel.CUSTOM, ResolveChannel.DIRECT),
            both.beforeGateway,
        )
        assertEquals(emptyList<ResolveChannel>(), both.afterGateway)
    }

    @Test
    fun plan_gatewayDisabledOrFirst() {
        // 网关关掉：其余按用户序竞速，没有串行阶段
        val noGateway = ResolvePlan.of(
            listOf(
                ResolveChannel.CUSTOM, ResolveChannel.GATEWAY, ResolveChannel.DIRECT,
            ),
            setOf(ResolveChannel.GATEWAY),
        )
        assertFalse(noGateway.gatewayEnabled)
        assertEquals(
            listOf(ResolveChannel.CUSTOM, ResolveChannel.DIRECT),
            noGateway.beforeGateway,
        )
        assertEquals(emptyList<ResolveChannel>(), noGateway.afterGateway)
        // 用户把网关排第一：网关先走，其余兜底（与旧路同形）
        val gatewayFirst = ResolvePlan.of(
            listOf(
                ResolveChannel.GATEWAY, ResolveChannel.CUSTOM, ResolveChannel.DIRECT,
            ),
            emptySet(),
        )
        assertEquals(emptyList<ResolveChannel>(), gatewayFirst.beforeGateway)
        assertEquals(
            listOf(ResolveChannel.CUSTOM, ResolveChannel.DIRECT),
            gatewayFirst.afterGateway,
        )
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
