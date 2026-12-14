package com.yieyu.core.player.playback

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Seek 防回跳门：seek 下发后 Exo 的 currentPosition 还停在旧位置一段
 * 时间，采样直接写回进度流就会先跳回旧位置再跳到目标。门在采样落进
 * 目标容差内（或超时/换歌）之前只呈现目标。
 */
class SeekPresentationGateTest {

    private val owner = "0|NETEASE|123"

    @Test
    fun noPendingSeek_samplePassesThrough() {
        val gate = SeekPresentationGate()
        assertEquals(5_000L, gate.present(owner, 5_000L, nowMs = 1_000L))
    }

    @Test
    fun pendingSeek_staleSampleHeldAtTarget() {
        val gate = SeekPresentationGate()
        gate.begin(owner, targetMs = 60_000L, nowMs = 1_000L)
        // Exo 还没落地：采样仍是 seek 前的旧位置，不许呈现出来
        assertEquals(60_000L, gate.present(owner, 10_000L, nowMs = 1_250L))
        assertEquals(60_000L, gate.present(owner, 10_250L, nowMs = 1_500L))
    }

    @Test
    fun sampleWithinTolerance_releasesGate() {
        val gate = SeekPresentationGate()
        gate.begin(owner, targetMs = 60_000L, nowMs = 1_000L)
        val landed = 60_000L - SeekPresentationGate.TOLERANCE_MS
        assertEquals(landed, gate.present(owner, landed, nowMs = 1_250L))
        // 交还后采样原样通过，哪怕又远离目标（用户又拖了/自然播放）
        assertEquals(70_000L, gate.present(owner, 70_000L, nowMs = 1_500L))
    }

    @Test
    fun sampleJustOutsideTolerance_stillHeld() {
        val gate = SeekPresentationGate()
        gate.begin(owner, targetMs = 60_000L, nowMs = 1_000L)
        val outside = 60_000L - SeekPresentationGate.TOLERANCE_MS - 1L
        assertEquals(60_000L, gate.present(owner, outside, nowMs = 1_250L))
    }

    @Test
    fun timeout_handsBackToSample() {
        val gate = SeekPresentationGate()
        gate.begin(owner, targetMs = 60_000L, nowMs = 1_000L)
        val deadline = 1_000L + SeekPresentationGate.TIMEOUT_MS
        assertEquals(60_000L, gate.present(owner, 10_000L, nowMs = deadline - 1L))
        // seek 落地失败/落点远超容差：超时交还真实采样，不永远钉在目标
        assertEquals(10_000L, gate.present(owner, 10_000L, nowMs = deadline))
    }

    @Test
    fun ownerChange_releasesGate() {
        val gate = SeekPresentationGate()
        gate.begin(owner, targetMs = 60_000L, nowMs = 1_000L)
        // 切歌后新歌的采样不能被上一首的 seek 目标钉住
        assertEquals(0L, gate.present("1|NETEASE|456", 0L, nowMs = 1_250L))
        assertEquals(3_000L, gate.present(owner, 3_000L, nowMs = 1_500L))
    }

    @Test
    fun newerSeek_supersedesOlderGeneration() {
        val gate = SeekPresentationGate()
        val first = gate.begin(owner, targetMs = 60_000L, nowMs = 1_000L)
        val second = gate.begin(owner, targetMs = 20_000L, nowMs = 1_100L)
        assertEquals(first + 1L, second)
        // 旧代次的迟到失效通知不能清掉新 seek 的门
        gate.invalidate(first)
        assertEquals(20_000L, gate.present(owner, 55_000L, nowMs = 1_250L))
        gate.invalidate(second)
        assertEquals(55_000L, gate.present(owner, 55_000L, nowMs = 1_500L))
    }

    @Test
    fun clear_releasesImmediately() {
        val gate = SeekPresentationGate()
        gate.begin(owner, targetMs = 60_000L, nowMs = 1_000L)
        gate.clear()
        assertEquals(10_000L, gate.present(owner, 10_000L, nowMs = 1_250L))
    }
}
