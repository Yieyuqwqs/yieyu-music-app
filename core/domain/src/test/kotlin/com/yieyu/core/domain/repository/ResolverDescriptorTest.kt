package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 解析器声明式 + 账号候选入序列 + 排序迁移（逻辑层）：
 * 候选序列的通道序与旧 ResolvePlan 金标逐格一致（网关位置零变化），
 * 账号候选只在已登录 && allowResolve && 有直连时占直连槽位入列，
 * 用途关回落 direct-anon；直连槽恒一个候选，不放大请求。
 */
class ResolverDescriptorTest {

    private val orders = listOf(
        ResolveChannel.DEFAULT_ORDER,
        listOf(ResolveChannel.CUSTOM, ResolveChannel.GATEWAY, ResolveChannel.DIRECT),
        listOf(ResolveChannel.GATEWAY, ResolveChannel.CUSTOM, ResolveChannel.DIRECT),
        listOf(ResolveChannel.CUSTOM, ResolveChannel.DIRECT, ResolveChannel.GATEWAY),
    )

    private fun account(loggedIn: Boolean, platform: MusicPlatform) =
        PlatformAccount(
            platform,
            if (loggedIn) {
                PlatformAccountState.LOGGED_IN
            } else {
                PlatformAccountState.LOGGED_OUT
            },
        )

    @Test
    fun candidateTable_channelOrderNeverMoves_accountOnlyWhenAllowed() {
        for (platform in MusicPlatform.entries) {
            for (loggedIn in listOf(false, true)) {
                for (allowResolve in listOf(false, true)) {
                    val can = canResolve(
                        account(loggedIn, platform),
                        CredentialUse(allowResolve = allowResolve),
                    )
                    for (order in orders) {
                        val plan = ResolvePlan.of(
                            order, emptySet(), platform,
                            accountCanResolve = can,
                        )
                        // 通道序 = 旧口径（不带账号参数时同一计划）
                        assertEquals(
                            ResolvePlan.of(order, emptySet(), platform).channels,
                            plan.channels,
                        )
                        val ids = plan.candidates.map { it.resolverId }
                        val expectAccount = can &&
                            ResolveChannel.DIRECT in plan.channels
                        assertEquals(
                            "$platform loggedIn=$loggedIn allow=$allowResolve " +
                                "order=$order ids=$ids",
                            expectAccount,
                            ids.any { it.startsWith("account:") },
                        )
                        // 直连槽恒一个候选：账号与匿名不同时入列
                        assertTrue(
                            ids.count {
                                it.startsWith("account:") ||
                                    it.startsWith("direct-anon:")
                            } <= 1,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun candidateExplicitSequences_defaultAndUserOrder() {
        val d = ResolveChannel.DEFAULT_ORDER
        fun ids(
            platform: MusicPlatform,
            can: Boolean,
            order: List<ResolveChannel> = d,
            scriptId: String? = null,
        ) = ResolvePlan.of(
            order, emptySet(), platform,
            accountCanResolve = can, scriptId = scriptId,
        ).candidates.map { it.resolverId }

        assertEquals(
            listOf("account:qq", "gateway", "script"),
            ids(MusicPlatform.QQ, can = true),
        )
        // 用途关/未登录：账号不入列，匿名直连占槽，其余不动
        assertEquals(
            listOf("direct-anon:qq", "gateway", "script"),
            ids(MusicPlatform.QQ, can = false),
        )
        // 网易云无直连：网关恒打头（《山丘》路径），不造账号候选
        assertEquals(
            listOf("gateway", "script"),
            ids(MusicPlatform.NETEASE, can = true),
        )
        assertEquals(
            listOf("account:qishui"),
            ids(MusicPlatform.QISHUI, can = true),
        )
        assertEquals(
            listOf("direct-anon:bilibili"),
            ids(MusicPlatform.BILIBILI, can = false),
        )
        // 用户序：脚本打头，账号候选跟直连槽走不抢位；脚本 id 显式
        assertEquals(
            listOf("script:s1", "gateway", "account:qq"),
            ids(
                MusicPlatform.QQ, can = true,
                order = listOf(
                    ResolveChannel.CUSTOM,
                    ResolveChannel.GATEWAY,
                    ResolveChannel.DIRECT,
                ),
                scriptId = "s1",
            ),
        )
        assertEquals(
            emptyList<String>(),
            ids(MusicPlatform.FANQIE, can = true),
        )
    }

    @Test
    fun attemptPlan_carriesResolverId_gatewayOnce() {
        val plan = ResolvePlan.of(
            ResolveChannel.DEFAULT_ORDER, emptySet(), MusicPlatform.QQ,
            accountCanResolve = true,
        )
        val attempts = AttemptPlan.build(
            plan.candidates, AudioQuality.FLAC, FailurePolicy.DEFAULT,
        )
        assertEquals(
            listOf(
                "account:qq" to AudioQuality.FLAC,
                "gateway" to AudioQuality.FLAC,
                "script" to AudioQuality.FLAC,
                "account:qq" to AudioQuality.HIGH,
                "account:qq" to AudioQuality.STANDARD,
            ),
            attempts.map { it.resolverId to it.quality },
        )
        // 网关内部梯子：计划里只出现一次，不重复打
        assertEquals(1, attempts.count { it.resolverId == "gateway" })
    }

    @Test
    fun gatewayDescriptor_sixFields_cardKeyRequiredForQqKugou() {
        val gateway = ResolverDescriptors.gateway
        assertEquals("gateway", gateway.id)
        assertEquals(
            listOf(
                "baseUrl", "allowCleartext", "apiKey",
                "gatewayCardKey", "keyHeader", "keyInQuery",
            ),
            gateway.settings.map { it.key },
        )
        assertEquals(
            listOf(
                SettingType.URI, SettingType.BOOLEAN, SettingType.SECRET,
                SettingType.SECRET, SettingType.TEXT, SettingType.BOOLEAN,
            ),
            gateway.settings.map { it.type },
        )
        val card = gateway.settings.single { it.key == "gatewayCardKey" }
        assertEquals(
            setOf(MusicPlatform.QQ, MusicPlatform.KUGOU),
            card.requiredForPlatforms,
        )
        assertTrue(!card.warning.isNullOrBlank())
        // 平台支持面由能力标记派生（单一事实源）
        assertEquals(
            MusicPlatform.entries.filter { it.resolvable }.toSet(),
            gateway.platforms,
        )
    }

    @Test
    fun missingRequired_cardKeyEmpty_warnsOnlyWhereRequired() {
        val gateway = ResolverDescriptors.gateway
        fun missing(platform: MusicPlatform, values: Map<String, String?>) =
            missingRequired(gateway, values, platform).map { it.key }

        assertEquals(listOf("gatewayCardKey"), missing(MusicPlatform.QQ, emptyMap()))
        assertEquals(
            listOf("gatewayCardKey"),
            missing(MusicPlatform.KUGOU, mapOf("gatewayCardKey" to "  ")),
        )
        assertEquals(emptyList<String>(), missing(MusicPlatform.NETEASE, emptyMap()))
        assertEquals(emptyList<String>(), missing(MusicPlatform.KUWO, emptyMap()))
        assertEquals(
            emptyList<String>(),
            missing(MusicPlatform.QQ, mapOf("gatewayCardKey" to "filled")),
        )
    }

    @Test
    fun accountAndDirectDescriptors_settingsAndPlatforms() {
        val account = ResolverDescriptors.account(MusicPlatform.QQ)
        assertEquals("account:qq", account.id)
        assertEquals(setOf(MusicPlatform.QQ), account.platforms)
        assertEquals(
            listOf("allowSyncPlaylists", "allowResolve"),
            account.settings.map { it.key },
        )
        assertTrue(account.settings.all { it.type == SettingType.BOOLEAN })
        assertTrue(account.settings.all { it.defaultValue == "true" })

        val anon = ResolverDescriptors.directAnon(MusicPlatform.KUGOU)
        assertEquals("direct-anon:kugou", anon.id)
        assertEquals(setOf(MusicPlatform.KUGOU), anon.platforms)
        assertTrue(anon.settings.isEmpty())

        // 通道聚合描述符（设置页文案数据层）：平台面同源派生
        assertEquals(
            MusicPlatform.entries.filter { it.directPlay }.toSet(),
            ResolverDescriptors.forChannel(ResolveChannel.DIRECT).platforms,
        )
        assertEquals(
            MusicPlatform.entries.filter { it.scriptResolvable }.toSet(),
            ResolverDescriptors.forChannel(ResolveChannel.CUSTOM).platforms,
        )
        assertEquals(
            "gateway",
            ResolverDescriptors.forChannel(ResolveChannel.GATEWAY).id,
        )
    }

    @Test
    fun orderMigration_oldNamesAndNewIds_bothReadable() {
        // 旧三通道排序持久化/旧备份可读
        assertEquals(
            listOf(
                ResolveChannel.CUSTOM,
                ResolveChannel.DIRECT,
                ResolveChannel.GATEWAY,
            ),
            ResolverOrder.parse("CUSTOM,DIRECT,GATEWAY"),
        )
        assertEquals(
            listOf(
                ResolveChannel.CUSTOM,
                ResolveChannel.DIRECT,
                ResolveChannel.GATEWAY,
            ),
            ResolverOrder.parseList(listOf("CUSTOM", "DIRECT", "GATEWAY")),
        )
        // 新 id 序可读，具体 id 归一到槽位
        assertEquals(
            listOf(
                ResolveChannel.CUSTOM,
                ResolveChannel.GATEWAY,
                ResolveChannel.DIRECT,
            ),
            ResolverOrder.parse("script,gateway,direct-anon"),
        )
        assertEquals(
            listOf(
                ResolveChannel.DIRECT,
                ResolveChannel.GATEWAY,
                ResolveChannel.CUSTOM,
            ),
            ResolverOrder.parse("account:qq,gateway,script:abc123"),
        )
        // 写出新 id 序并往返
        val order = listOf(
            ResolveChannel.CUSTOM,
            ResolveChannel.GATEWAY,
            ResolveChannel.DIRECT,
        )
        assertEquals("script,gateway,direct-anon", ResolverOrder.toRaw(order))
        assertEquals(
            listOf("script", "gateway", "direct-anon"),
            ResolverOrder.toIdList(order),
        )
        assertEquals(order, ResolverOrder.parse(ResolverOrder.toRaw(order)))
        // 脏数据补齐完整排列，不丢通道
        assertEquals(
            ResolveChannel.DEFAULT_ORDER,
            ResolverOrder.parse(null),
        )
        assertEquals(
            ResolveChannel.entries.toSet(),
            ResolverOrder.parse("gateway,垃圾,gateway").toSet(),
        )
        // 旧入口 parseOrder 同口径（旧调用方不破）
        assertEquals(
            ResolverOrder.parse("CUSTOM,DIRECT,GATEWAY"),
            ResolveChannel.parseOrder("CUSTOM,DIRECT,GATEWAY"),
        )
    }

    @Test
    fun canResolve_singleDerivation() {
        // 已登录 && allowResolve && 有直连，三者缺一不可
        assertTrue(
            canResolve(
                account(true, MusicPlatform.QQ),
                CredentialUse(allowResolve = true),
            ),
        )
        assertFalse(
            canResolve(
                account(true, MusicPlatform.QQ),
                CredentialUse(allowResolve = false),
            ),
        )
        assertFalse(
            canResolve(
                account(false, MusicPlatform.QQ),
                CredentialUse(allowResolve = true),
            ),
        )
        // 网易云无直连解析：登录+用途开也不造账号解析
        assertFalse(
            canResolve(
                account(true, MusicPlatform.NETEASE),
                CredentialUse(allowResolve = true),
            ),
        )
        assertFalse(canResolve(null, CredentialUse()))
        // 过期态不算已登录
        assertFalse(
            canResolve(
                PlatformAccount(
                    MusicPlatform.QQ, PlatformAccountState.EXPIRED,
                ),
                CredentialUse(),
            ),
        )
    }
}
