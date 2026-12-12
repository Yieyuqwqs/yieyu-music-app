package com.yieyu.core.player

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 自动推进纯逻辑：歌播完必须自己往下走（2026-12-12 真机反馈
 * 「听完不自动下一首、手动点才行」）。判定收口在
 * [AutoAdvancePolicy]，这里守住每种模式/意图下的去向。
 */
class AutoAdvancePolicyTest {

    // ---- warmUp 目标：认 Exo 当前/下一首，不只认还没跟上的 state ----

    @Test
    fun warmUpTarget_acceptsExoNextWhenStateStillOnPrevious() {
        // 自动推进瞬间：Exo 当前=1、下一首=2，state 还停在 0；
        // 目标歌在下标 1（Exo 已切到它）必须认，不能被守卫挡死
        val keys = listOf("NETEASE|a", "NETEASE|b", "NETEASE|c")
        assertEquals(
            1,
            AutoAdvancePolicy.warmUpTargetIndex(
                songKey = "NETEASE|b",
                candidateIndices = listOf(1, 2, 0),
                keyAt = { keys.getOrNull(it) },
            ),
        )
        // 目标还是下一首（预加载撞 UrlNotReady）同样要认
        assertEquals(
            2,
            AutoAdvancePolicy.warmUpTargetIndex(
                songKey = "NETEASE|c",
                candidateIndices = listOf(1, 2, 0),
                keyAt = { keys.getOrNull(it) },
            ),
        )
    }

    @Test
    fun warmUpTarget_rejectsSongUserAlreadyLeft() {
        val keys = listOf("NETEASE|a", "NETEASE|b", "NETEASE|c")
        // 候选之外（用户已切走的旧解析）不回魂
        assertNull(
            AutoAdvancePolicy.warmUpTargetIndex(
                songKey = "NETEASE|c",
                candidateIndices = listOf(0, 1, 0),
                keyAt = { keys.getOrNull(it) },
            ),
        )
        // INDEX_UNSET（-1）候选不越界
        assertNull(
            AutoAdvancePolicy.warmUpTargetIndex(
                songKey = "NETEASE|a",
                candidateIndices = listOf(-1, -1, -1),
                keyAt = { keys.getOrNull(it) },
            ),
        )
    }

    // ---- 外部控制器改 repeat/shuffle：同步回界面模式 ----

    @Test
    fun playModeOf_externalRepeatShuffleSyncsBack() {
        assertEquals(
            PlayMode.SHUFFLE,
            AutoAdvancePolicy.playModeOf(
                Player.REPEAT_MODE_ALL, shuffleEnabled = true, PlayMode.LIST_LOOP,
            ),
        )
        assertEquals(
            PlayMode.SINGLE_LOOP,
            AutoAdvancePolicy.playModeOf(
                Player.REPEAT_MODE_ONE, shuffleEnabled = false, PlayMode.LIST_LOOP,
            ),
        )
        assertEquals(
            PlayMode.LIST_LOOP,
            AutoAdvancePolicy.playModeOf(
                Player.REPEAT_MODE_ALL, shuffleEnabled = false, PlayMode.SHUFFLE,
            ),
        )
        // repeat OFF 界面无对应模式：保留当前，ENDED 安全网按它推进
        assertEquals(
            PlayMode.LIST_LOOP,
            AutoAdvancePolicy.playModeOf(
                Player.REPEAT_MODE_OFF, shuffleEnabled = false, PlayMode.LIST_LOOP,
            ),
        )
        // shuffle+repeat-one 组合界面表达不了：认随机，归一由调用方做
        assertEquals(
            PlayMode.SHUFFLE,
            AutoAdvancePolicy.playModeOf(
                Player.REPEAT_MODE_ONE, shuffleEnabled = true, PlayMode.SINGLE_LOOP,
            ),
        )
    }

    // ---- ENDED 去向 ----

    private fun ended(
        playMode: PlayMode = PlayMode.LIST_LOOP,
        queueSize: Int = 3,
        currentIndex: Int = 0,
        exoNextIndex: Int = 1,
        wantPlay: Boolean = true,
        sleepStopDue: Boolean = false,
    ) = AutoAdvancePolicy.endedAction(
        playMode, queueSize, currentIndex, exoNextIndex, wantPlay, sleepStopDue,
    )

    @Test
    fun ended_listLoopAdvancesAndWrapsAtTail() {
        assertEquals(
            AutoAdvancePolicy.EndedAction.AdvanceTo(1),
            ended(currentIndex = 0, exoNextIndex = 1),
        )
        // 队尾且 Exo repeat 被改关（next=INDEX_UNSET）：绕回队首，不停曲尾
        assertEquals(
            AutoAdvancePolicy.EndedAction.AdvanceTo(0),
            ended(currentIndex = 2, exoNextIndex = -1),
        )
    }

    @Test
    fun ended_shuffleUsesExoNextIndex() {
        assertEquals(
            AutoAdvancePolicy.EndedAction.AdvanceTo(2),
            ended(playMode = PlayMode.SHUFFLE, currentIndex = 0, exoNextIndex = 2),
        )
        // 随机拿不到下一首时顺序绕回，宁可顺序也别停
        assertEquals(
            AutoAdvancePolicy.EndedAction.AdvanceTo(1),
            ended(playMode = PlayMode.SHUFFLE, currentIndex = 0, exoNextIndex = -1),
        )
    }

    @Test
    fun ended_singleLoopAndSingleSongReplay() {
        assertEquals(
            AutoAdvancePolicy.EndedAction.ReplayCurrent,
            ended(playMode = PlayMode.SINGLE_LOOP, currentIndex = 1, exoNextIndex = 1),
        )
        assertEquals(
            AutoAdvancePolicy.EndedAction.ReplayCurrent,
            ended(queueSize = 1, currentIndex = 0, exoNextIndex = 0),
        )
    }

    // ---- 曲尾卡死：不发 ENDED/transition 的停法靠 ticker 兜底 ----

    private fun stuck(
        playMode: PlayMode = PlayMode.LIST_LOOP,
        wantPlay: Boolean = true,
        sleepStopDue: Boolean = false,
        positionMs: Long = 180_000L,
        durationMs: Long = 180_000L,
        playbackState: Int = Player.STATE_READY,
        isPlaying: Boolean = false,
        suppressed: Boolean = false,
        stuckForMs: Long = 600L,
    ) = AutoAdvancePolicy.stuckAtEndAction(
        playMode = playMode,
        queueSize = 3,
        currentIndex = 0,
        exoNextIndex = 1,
        wantPlay = wantPlay,
        sleepStopDue = sleepStopDue,
        positionMs = positionMs,
        durationMs = durationMs,
        playbackState = playbackState,
        isPlaying = isPlaying,
        suppressed = suppressed,
        stuckForMs = stuckForMs,
    )

    @Test
    fun stuck_draggedToExactEndReadyAdvancesAfterGrace() {
        // 拖到正好曲尾停 READY 不发事件：宽限到就推进
        assertEquals(AutoAdvancePolicy.EndedAction.AdvanceTo(1), stuck())
        // 宽限未到不抢 Exo 自己的 transition
        assertNull(stuck(stuckForMs = 250L))
    }

    @Test
    fun stuck_bufferingGetsLongerGrace() {
        // BUFFERING 可能真在加载尾段/下一首，2s 内不推进
        assertNull(stuck(playbackState = Player.STATE_BUFFERING, stuckForMs = 1_000L))
        assertEquals(
            AutoAdvancePolicy.EndedAction.AdvanceTo(1),
            stuck(playbackState = Player.STATE_BUFFERING, stuckForMs = 2_000L),
        )
    }

    @Test
    fun stuck_notCandidateWhenPausedPlayingSuppressedOrMidSong() {
        // 用户暂停贴尾：不擅自推进
        assertNull(stuck(wantPlay = false))
        // 正在播到曲尾：Exo 自己会 transition
        assertNull(stuck(isPlaying = true))
        // 系统压制（瞬时焦点丢失）：不跟打断策略打架
        assertNull(stuck(suppressed = true))
        // 曲中停顿不是曲尾卡死
        assertNull(stuck(positionMs = 90_000L))
        // 时长未知不猜
        assertNull(stuck(durationMs = 0L, positionMs = 0L))
    }

    @Test
    fun stuck_singleLoopReplaysAndSleepStops() {
        assertEquals(
            AutoAdvancePolicy.EndedAction.ReplayCurrent,
            stuck(playMode = PlayMode.SINGLE_LOOP),
        )
        assertEquals(
            AutoAdvancePolicy.EndedAction.Stop,
            stuck(sleepStopDue = true),
        )
    }

    @Test
    fun ended_stopsWithoutIntentOrWhenSleepTimerDue() {
        // 用户已暂停：播完就停，不擅自推进
        assertEquals(
            AutoAdvancePolicy.EndedAction.Stop,
            ended(wantPlay = false),
        )
        // 「播完本曲停」到点：停，不推进到下一首
        assertEquals(
            AutoAdvancePolicy.EndedAction.Stop,
            ended(sleepStopDue = true),
        )
        // 空队列无处可推进
        assertEquals(
            AutoAdvancePolicy.EndedAction.Stop,
            ended(queueSize = 0, currentIndex = 0, exoNextIndex = -1),
        )
    }
}
