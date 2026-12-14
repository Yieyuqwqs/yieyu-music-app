package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 失败三步 + 一维计划（MPDL 结构）：排序决定嵌套、开关决定展开维度、
 * 跳歌是终点标记、连续失败有界。数字都从实现推导，不心算。
 */
class FailurePolicyTest {

    private val channels = listOf(
        ResolveChannel.DIRECT,
        ResolveChannel.GATEWAY,
        ResolveChannel.CUSTOM,
    )

    // 槽位 id 候选：与 ResolveAttempt 缺省 resolverId 同口径，
    // 旧断言的尝试相等性不变；具体 id 序列见 ResolverDescriptorTest
    private val candidates = channels.map { ResolverCandidate(it.slotId, it) }

    @Test
    fun defaultPolicy_switchOuterDegradeInner() {
        val plan = AttemptPlan.build(candidates, AudioQuality.FLAC, FailurePolicy.DEFAULT)
        assertEquals(
            ResolveAttempt(ResolveChannel.DIRECT, AudioQuality.FLAC),
            plan.first(),
        )
        // 换服务在前：同音质先换遍通道，再降一档
        assertEquals(
            channels.map { ResolveAttempt(it, AudioQuality.FLAC) },
            plan.take(channels.size),
        )
        assertEquals(
            ResolveAttempt(ResolveChannel.DIRECT, AudioQuality.HIGH),
            plan[channels.size],
        )
        // 网关/脚本内部已有降档梯子：计划里每通道只出现一次，
        // 低档只剩直连逐档（结构去重，不重复打同档）
        assertEquals(
            listOf(
                ResolveAttempt(ResolveChannel.DIRECT, AudioQuality.FLAC),
                ResolveAttempt(ResolveChannel.GATEWAY, AudioQuality.FLAC),
                ResolveAttempt(ResolveChannel.CUSTOM, AudioQuality.FLAC),
                ResolveAttempt(ResolveChannel.DIRECT, AudioQuality.HIGH),
                ResolveAttempt(ResolveChannel.DIRECT, AudioQuality.STANDARD),
            ),
            plan,
        )
    }

    @Test
    fun degradeFirst_sameChannelDownTheLadder() {
        val policy = FailurePolicy(
            order = listOf(
                FailureStep.DEGRADE_QUALITY,
                FailureStep.SWITCH_SERVICE,
                FailureStep.SKIP_SONG,
            ),
        )
        val plan = AttemptPlan.build(candidates, AudioQuality.FLAC, policy)
        assertEquals(
            AudioQuality.FLAC.ladderFrom().map {
                ResolveAttempt(ResolveChannel.DIRECT, it)
            },
            plan.take(AudioQuality.FLAC.ladderFrom().size),
        )
    }

    @Test
    fun toggles_limitDimensions() {
        val noDegrade = AttemptPlan.build(
            candidates,
            AudioQuality.HIGH,
            FailurePolicy(disabled = setOf(FailureStep.DEGRADE_QUALITY)),
        )
        assertEquals(channels.map { ResolveAttempt(it, AudioQuality.HIGH) }, noDegrade)

        val noSwitch = AttemptPlan.build(
            candidates,
            AudioQuality.HIGH,
            FailurePolicy(disabled = setOf(FailureStep.SWITCH_SERVICE)),
        )
        assertTrue(noSwitch.all { it.channel == ResolveChannel.DIRECT })
        assertEquals(AudioQuality.HIGH.ladderFrom().size, noSwitch.size)
        assertFalse(
            FailurePolicy(disabled = setOf(FailureStep.SWITCH_SERVICE))
                .switchServiceActive,
        )
    }

    @Test
    fun skipFirst_onlyBaseAttempt_andSkipOffUnblocks() {
        val skipFirst = FailurePolicy(
            order = listOf(
                FailureStep.SKIP_SONG,
                FailureStep.DEGRADE_QUALITY,
                FailureStep.SWITCH_SERVICE,
            ),
        )
        assertEquals(
            listOf(ResolveAttempt(ResolveChannel.DIRECT, AudioQuality.HIGH)),
            AttemptPlan.build(candidates, AudioQuality.HIGH, skipFirst),
        )
        // 跳歌关掉：终点标记失效，后面的步照常展开
        val skipOff = skipFirst.withEnabled(FailureStep.SKIP_SONG, false)
        assertTrue(
            AttemptPlan.build(candidates, AudioQuality.HIGH, skipOff).size > 1,
        )
        assertFalse(skipOff.skipEnabled)
    }

    @Test
    fun resumeAfter_dropsWalkedPrefix() {
        val plan = AttemptPlan.build(
            candidates,
            AudioQuality.FLAC,
            FailurePolicy.DEFAULT,
            resumeAfter = ResolveAttempt(ResolveChannel.GATEWAY, AudioQuality.FLAC),
        )
        assertEquals(
            ResolveAttempt(ResolveChannel.CUSTOM, AudioQuality.FLAC),
            plan.first(),
        )
        assertEquals(
            listOf(
                ResolveAttempt(ResolveChannel.CUSTOM, AudioQuality.FLAC),
                ResolveAttempt(ResolveChannel.DIRECT, AudioQuality.HIGH),
                ResolveAttempt(ResolveChannel.DIRECT, AudioQuality.STANDARD),
            ),
            plan,
        )
        assertFalse(
            ResolveAttempt(ResolveChannel.DIRECT, AudioQuality.FLAC) in plan,
        )
    }

    @Test
    fun canAutoSkip_boundedAndRateLimitStops() {
        val policy = FailurePolicy.DEFAULT
        assertTrue(policy.canAutoSkip(1, queueSize = 3, rateLimited = false))
        assertFalse(policy.canAutoSkip(3, queueSize = 3, rateLimited = false))
        assertFalse(
            policy.canAutoSkip(
                FailurePolicy.MAX_CONSECUTIVE_AUTO_SKIPS + 1,
                queueSize = 1000,
                rateLimited = false,
            ),
        )
        assertFalse(policy.canAutoSkip(1, queueSize = 3, rateLimited = true))
        assertFalse(
            policy.withEnabled(FailureStep.SKIP_SONG, false)
                .canAutoSkip(1, queueSize = 3, rateLimited = false),
        )
    }

    @Test
    fun parseAndMoveUp_roundTrip() {
        val policy = FailurePolicy.DEFAULT
            .moveUp(FailureStep.SKIP_SONG)
            .withEnabled(FailureStep.DEGRADE_QUALITY, false)
        val parsed = FailurePolicy.parse(policy.orderToRaw(), policy.disabledToRaw())
        assertEquals(policy.normalized(), parsed)
        // 已在最前上移恒等；脏数据补齐全排列
        assertEquals(
            FailurePolicy.DEFAULT,
            FailurePolicy.DEFAULT.moveUp(FailureStep.SWITCH_SERVICE),
        )
        assertEquals(
            FailureStep.entries.toSet(),
            FailurePolicy.parse("SKIP_SONG,垃圾", "不存在").order.toSet(),
        )
    }

    @Test
    fun basicAttempt_firstChannelRequestedQualityOnly() {
        // 预取只走基础尝试：首选通道 × 请求档，不展开失败步
        assertEquals(
            listOf(ResolveAttempt(ResolveChannel.GATEWAY, AudioQuality.FLAC)),
            AttemptPlan.basic(
                listOf(ResolveChannel.GATEWAY, ResolveChannel.CUSTOM)
                    .map { ResolverCandidate(it.slotId, it) },
                AudioQuality.FLAC,
            ),
        )
        assertTrue(AttemptPlan.basic(emptyList(), AudioQuality.FLAC).isEmpty())
        // 无直连平台（网易云形态）计划只剩两通道各一次，首尝试不变
        assertEquals(
            listOf(
                ResolveAttempt(ResolveChannel.GATEWAY, AudioQuality.FLAC),
                ResolveAttempt(ResolveChannel.CUSTOM, AudioQuality.FLAC),
            ),
            AttemptPlan.build(
                listOf(ResolveChannel.GATEWAY, ResolveChannel.CUSTOM)
                    .map { ResolverCandidate(it.slotId, it) },
                AudioQuality.FLAC,
                FailurePolicy.DEFAULT,
            ),
        )
    }

    @Test
    fun resolveCredential_onlyApplicableWithDirectPlay() {
        // 网易云/酷我无直连解析：「用于解析」开关不适用，不许假开关
        assertFalse(MusicPlatform.NETEASE.resolveCredentialApplicable)
        assertFalse(MusicPlatform.KUWO.resolveCredentialApplicable)
        assertTrue(MusicPlatform.QQ.resolveCredentialApplicable)
        assertTrue(MusicPlatform.BILIBILI.resolveCredentialApplicable)
    }

    @Test
    fun credentialUse_defaultsKeepVerifiedBehavior() {
        // 默认双开 = 现状（登录态已用于直连解析且真机验证过）
        val use = CredentialUse()
        assertTrue(use.allows(CredentialPurpose.SYNC_PLAYLISTS))
        assertTrue(use.allows(CredentialPurpose.RESOLVE))
        val syncOnly = use.copy(allowResolve = false)
        assertTrue(syncOnly.allows(CredentialPurpose.SYNC_PLAYLISTS))
        assertFalse(syncOnly.allows(CredentialPurpose.RESOLVE))
    }
}
