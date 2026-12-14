package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 解析通道顺序的持久化往返、串行执行计划与本地歌曲短路判定：顺序读脏了也不能丢通道（丢了就永远轮不到那个通道），
 * 默认序按平台能用的先走，本地 id 识别错了会把 content Uri 送去联网解析。 */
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
    fun plan_defaultOrderDirectFirstScriptReachable() {
        val d = ResolveChannel.DEFAULT_ORDER
        fun plan(
            platform: MusicPlatform,
            disabled: Set<ResolveChannel> = emptySet(),
        ) = ResolvePlan.of(d, disabled, platform).channels

        // 能用的接着用：QQ/酷狗原本靠直连能听，默认直连打头，不行串行换网关、再换脚本；脚本默认必须进计划，
        // 只走网关单路时直连与导入的音源脚本根本轮不到。
        for (platform in listOf(MusicPlatform.QQ, MusicPlatform.KUGOU)) {
            assertEquals(
                listOf(
                    ResolveChannel.DIRECT, ResolveChannel.GATEWAY, ResolveChannel.CUSTOM,
                ),
                plan(platform),
            )
        }
        // 无直连的网易云/酷我网关打头（旧路原样），脚本兜底
        for (platform in listOf(MusicPlatform.NETEASE, MusicPlatform.KUWO)) {
            assertEquals(
                listOf(ResolveChannel.GATEWAY, ResolveChannel.CUSTOM),
                plan(platform),
            )
        }
        // 汽水网关链加密不可播，默认链不带网关；哔哩/JOOX 只直连
        for (platform in listOf(
            MusicPlatform.QISHUI,
            MusicPlatform.BILIBILI,
            MusicPlatform.JOOX,
        )) {
            assertEquals(listOf(ResolveChannel.DIRECT), plan(platform))
        }
        assertEquals(emptyList<ResolveChannel>(), plan(MusicPlatform.FANQIE))

        // 关掉打头通道，其余能用且启用的按默认链串行顶上
        assertEquals(
            listOf(ResolveChannel.GATEWAY, ResolveChannel.CUSTOM),
            plan(MusicPlatform.QQ, setOf(ResolveChannel.DIRECT)),
        )
        assertEquals(
            listOf(ResolveChannel.DIRECT, ResolveChannel.CUSTOM),
            plan(MusicPlatform.QQ, setOf(ResolveChannel.GATEWAY)),
        )
        assertEquals(
            listOf(ResolveChannel.CUSTOM),
            plan(MusicPlatform.NETEASE, setOf(ResolveChannel.GATEWAY)),
        )
        assertEquals(
            emptyList<ResolveChannel>(),
            plan(MusicPlatform.QISHUI, setOf(ResolveChannel.DIRECT)),
        )
    }

    @Test
    fun plan_userOrderRunsSeriallyInThatOrder() {
        // 用户明确排过序：能用且启用的通道按用户序串行逐个试，
        // 不能用的通道（网易云直连）不进计划白打请求
        assertEquals(
            listOf(
                ResolveChannel.CUSTOM, ResolveChannel.GATEWAY,
            ),
            ResolvePlan.of(
                listOf(
                    ResolveChannel.CUSTOM, ResolveChannel.GATEWAY, ResolveChannel.DIRECT,
                ),
                emptySet(),
                MusicPlatform.NETEASE,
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
                MusicPlatform.QQ,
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
                MusicPlatform.KUGOU,
            ).channels,
        )
        // 全关掉：计划为空，组装层据此报「打开至少一个」
        assertEquals(
            emptyList<ResolveChannel>(),
            ResolvePlan.of(
                ResolveChannel.DEFAULT_ORDER,
                ResolveChannel.entries.toSet(),
                MusicPlatform.NETEASE,
            ).channels,
        )
    }

    @Test
    fun plan_thirdPartyOffKeepsOnlyDirect() {
        // 总开关关：网关/脚本不参与，个人账号直连不受影响
        assertEquals(
            listOf(ResolveChannel.DIRECT),
            ResolvePlan.of(
                ResolveChannel.DEFAULT_ORDER, emptySet(), MusicPlatform.QQ,
                thirdPartyEnabled = false,
            ).channels,
        )
        assertEquals(
            emptyList<ResolveChannel>(),
            ResolvePlan.of(
                ResolveChannel.DEFAULT_ORDER, emptySet(), MusicPlatform.NETEASE,
                thirdPartyEnabled = false,
            ).channels,
        )
        // 用户序下同样只剩直连，相对序不乱
        assertEquals(
            listOf(ResolveChannel.DIRECT),
            ResolvePlan.of(
                listOf(
                    ResolveChannel.CUSTOM, ResolveChannel.DIRECT,
                    ResolveChannel.GATEWAY,
                ),
                emptySet(), MusicPlatform.KUGOU, thirdPartyEnabled = false,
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
