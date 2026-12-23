package com.yieyu.music

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** QQ 听歌状态同步调度：seek 落点立刻报、防抖合并、暂停拖动也报、续报保鲜。 */
class QqListeningSyncTest {

    @Test
    fun seekJumpDetectedPlayingAndPaused() {
        // 正常播放 250ms 采样增量不算跳变
        assertFalse(qqSeekJumped(10_000L, 10_250L, playing = true))
        // 拖到新落点（前进/后退都算）
        assertTrue(qqSeekJumped(10_000L, 60_000L, playing = true))
        assertTrue(qqSeekJumped(60_000L, 5_000L, playing = true))
        // 暂停时进度动了就是拖动
        assertFalse(qqSeekJumped(10_000L, 10_000L, playing = false))
        assertTrue(qqSeekJumped(10_000L, 45_000L, playing = false))
    }

    @Test
    fun seekReportsAfterDebounceNotImmediately() {
        // 刚落点 500ms：还在防抖窗口，来回拖继续合并
        assertFalse(
            qqListeningDue(
                nowMs = 10_500L, lastReportAtMs = 0L,
                seekPendingSinceMs = 10_000L, playing = true, enabled = true,
            ),
        )
        // 落点稳定 800ms：立刻上报，不等 30 秒续报
        assertTrue(
            qqListeningDue(
                nowMs = 10_800L, lastReportAtMs = 10_000L,
                seekPendingSinceMs = 10_000L, playing = true, enabled = true,
            ),
        )
        // 暂停拖动同样报
        assertTrue(
            qqListeningDue(
                nowMs = 10_800L, lastReportAtMs = 10_000L,
                seekPendingSinceMs = 10_000L, playing = false, enabled = true,
            ),
        )
    }

    @Test
    fun periodicRefreshAndSwitch() {
        // 首报到期、30 秒续报到期
        assertTrue(
            qqListeningDue(100_000L, 0L, null, playing = true, enabled = true),
        )
        assertFalse(
            qqListeningDue(100_000L, 90_000L, null, playing = true, enabled = true),
        )
        // 暂停不续报；开关关永不报（含 seek）
        assertFalse(
            qqListeningDue(100_000L, 0L, null, playing = false, enabled = true),
        )
        assertFalse(
            qqListeningDue(100_000L, 0L, 90_000L, playing = true, enabled = false),
        )
    }
}
