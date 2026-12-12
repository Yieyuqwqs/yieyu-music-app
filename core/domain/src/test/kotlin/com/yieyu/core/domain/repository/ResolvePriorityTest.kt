package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 解析通道顺序的持久化往返、串行执行计划与本地歌曲短路判定：顺序读脏了
 * 也不能丢通道（丢了就永远轮不到那个通道），默认序只走网关旧路不兜底，
 * 本地 id 识别错了会把 content Uri 送去联网解析。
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
    fun plan_defaultOrderOnlyGatewayNoFallback() {
        // 默认序（用户没排过）：只走网关旧路，直连/自定义不兜底，
        // 失败由组装层直接抛网关错误——计划里就不能有别的通道
        assertEquals(
            listOf(ResolveChannel.GATEWAY),
            ResolvePlan.of(ResolveChannel.DEFAULT_ORDER, emptySet()).channels,
        )
        // 默认序下关掉任一非网关通道：仍是只有网关，不冒出兜底
        for (disabled in listOf(
            setOf(ResolveChannel.CUSTOM),
            setOf(ResolveChannel.DIRECT),
            setOf(ResolveChannel.DIRECT, ResolveChannel.CUSTOM),
        )) {
            assertEquals(
                listOf(ResolveChannel.GATEWAY),
                ResolvePlan.of(ResolveChannel.DEFAULT_ORDER, disabled).channels,
            )
        }
    }

    @Test
    fun plan_userOrderRunsSeriallyInThatOrder() {
        // 用户明确排过序：启用通道按用户序串行逐个试（含网关在
        // 它被排到的位置），组装层成功即停、不并行竞速
        assertEquals(
            listOf(
                ResolveChannel.CUSTOM, ResolveChannel.GATEWAY, ResolveChannel.DIRECT,
            ),
            ResolvePlan.of(
                listOf(
                    ResolveChannel.CUSTOM, ResolveChannel.GATEWAY, ResolveChannel.DIRECT,
                ),
                emptySet(),
            ).channels,
        )
        assertEquals(
            listOf(
                ResolveChannel.CUSTOM, ResolveChannel.DIRECT, ResolveChannel.GATEWAY,
            ),
            ResolvePlan.of(
                listOf(
                    ResolveChannel.CUSTOM, ResolveChannel.DIRECT, ResolveChannel.GATEWAY,
                ),
                emptySet(),
            ).channels,
        )
        // 用户把网关排第一（非默认序）：网关先走，其余仍按序串行兜底，
        // 与默认序的「只有网关」不同——排过序才有兜底
        assertEquals(
            listOf(
                ResolveChannel.GATEWAY, ResolveChannel.CUSTOM, ResolveChannel.DIRECT,
            ),
            ResolvePlan.of(
                listOf(
                    ResolveChannel.GATEWAY, ResolveChannel.CUSTOM, ResolveChannel.DIRECT,
                ),
                emptySet(),
            ).channels,
        )
        // 排过序又关掉一个通道：跳过它，相对序不变
        assertEquals(
            listOf(ResolveChannel.CUSTOM, ResolveChannel.GATEWAY),
            ResolvePlan.of(
                listOf(
                    ResolveChannel.CUSTOM, ResolveChannel.GATEWAY, ResolveChannel.DIRECT,
                ),
                setOf(ResolveChannel.DIRECT),
            ).channels,
        )
    }

    @Test
    fun plan_gatewayDisabledRunsRemainingSerially() {
        // 网关被关掉：其余通道串行。默认序下即直连 → 自定义
        assertEquals(
            listOf(ResolveChannel.DIRECT, ResolveChannel.CUSTOM),
            ResolvePlan.of(
                ResolveChannel.DEFAULT_ORDER, setOf(ResolveChannel.GATEWAY),
            ).channels,
        )
        // 排过序且关网关：按用户序走剩下的
        assertEquals(
            listOf(ResolveChannel.CUSTOM, ResolveChannel.DIRECT),
            ResolvePlan.of(
                listOf(
                    ResolveChannel.CUSTOM, ResolveChannel.GATEWAY, ResolveChannel.DIRECT,
                ),
                setOf(ResolveChannel.GATEWAY),
            ).channels,
        )
        // 全关掉：计划为空，组装层据此报「打开至少一个」
        assertEquals(
            emptyList<ResolveChannel>(),
            ResolvePlan.of(
                ResolveChannel.DEFAULT_ORDER, ResolveChannel.entries.toSet(),
            ).channels,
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
