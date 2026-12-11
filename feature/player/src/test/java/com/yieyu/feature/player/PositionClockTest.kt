package com.yieyu.feature.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PositionClockTest {

    @Test
    fun extrapolatesAtSpeedAndFreezesWhenPaused() {
        val clock = PositionClock(initialMs = 10_000L, nowUptimeMs = 1_000L)
        // 暂停：不外推
        assertEquals(10_000L, clock.positionAt(5_000L))
        clock.rebase(uptimeMs = 1_000L, playing = true, speed = 2f)
        // 2 倍速：500ms 墙钟 = 1000ms 歌曲位置
        assertEquals(11_000L, clock.positionAt(1_500L))
        // 变速先结算：切到 0.5 倍速位置不跳，之后按新速率走
        clock.rebase(uptimeMs = 1_500L, playing = true, speed = 0.5f)
        assertEquals(11_000L, clock.positionAt(1_500L))
        assertEquals(11_250L, clock.positionAt(2_000L))
        // 暂停冻结在结算点
        clock.rebase(uptimeMs = 2_000L, playing = false, speed = 0.5f)
        assertEquals(11_250L, clock.positionAt(9_000L))
    }

    @Test
    fun smallDriftCorrectsPartiallyWithoutJump() {
        val clock = PositionClock(initialMs = 0L, nowUptimeMs = 0L)
        clock.rebase(uptimeMs = 0L, playing = true, speed = 1f)
        // 250ms 后真实位置 300（显示预测 250，漂移 +50）：只修正 65%
        val refresh = clock.calibrate(sampleMs = 300L, uptimeMs = 250L)
        assertFalse(refresh)
        assertEquals(282L, clock.positionAt(250L))
        // 下一 tick 继续收敛，不回跳
        clock.calibrate(sampleMs = 550L, uptimeMs = 500L)
        val pos = clock.positionAt(500L)
        assertTrue(pos in 540L..550L)
    }

    @Test
    fun largeDriftSnapsImmediately() {
        val clock = PositionClock(initialMs = 60_000L, nowUptimeMs = 0L)
        clock.rebase(uptimeMs = 0L, playing = true, speed = 1f)
        // seek 回开头：直接落点并要求立刻刷新
        assertTrue(clock.calibrate(sampleMs = 0L, uptimeMs = 250L))
        assertEquals(0L, clock.positionAt(250L))
    }

    @Test
    fun pausedSampleSnaps() {
        val clock = PositionClock(initialMs = 5_000L, nowUptimeMs = 0L)
        // 暂停态通知栏 seek：采样直接落点
        assertTrue(clock.calibrate(sampleMs = 8_000L, uptimeMs = 100L))
        assertEquals(8_000L, clock.positionAt(100L))
    }
}
