package com.yieyu.feature.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverRotationTest {

    /** 按 16ms 一帧推进 [durationMs]，返回最后一帧角度 */
    private fun DiscSpinState.runFrames(durationMs: Long, playing: Boolean): Float {
        var angle = angleDeg
        var elapsed = 0L
        while (elapsed < durationMs) {
            angle = advance(FRAME_MS, playing)
            elapsed += FRAME_MS
        }
        return angle
    }

    @Test
    fun spinUp_easesInInsteadOfInstantFullSpeed() {
        val spin = DiscSpinState()
        var previousSpeed = spin.speed
        repeat(10) {
            spin.advance(FRAME_MS, playing = true)
            assertTrue("转速应单调爬升", spin.speed > previousSpeed)
            previousSpeed = spin.speed
        }
        assertTrue("起转初期不该瞬间全速", spin.speed < 1f)
        spin.runFrames(1_000L, playing = true)
        assertTrue("约 1s 后应接近全速", spin.speed > 0.99f)
        // 缓升期转角小于一上来就全速的转角，但已转过半程以上
        val fullSpeedAngle = 1_160f * 360f / DiscSpinState.REVOLUTION_MS
        assertTrue(spin.angleDeg in (fullSpeedAngle / 2f)..fullSpeedAngle)
    }

    @Test
    fun pause_decaysToStopAndRetainsAngle() {
        val spin = DiscSpinState()
        spin.runFrames(2_000L, playing = true)
        spin.runFrames(2_000L, playing = false)
        assertFalse("暂停后应停稳，帧循环可退出", spin.isSpinning)
        assertEquals(0f, spin.speed, 0f)
        val retained = spin.angleDeg
        // 停稳后再推进暂停帧：角度纹丝不动，不回跳不漂移
        assertEquals(retained, spin.runFrames(1_000L, playing = false), 0f)
    }

    @Test
    fun resume_continuesFromRetainedAngleWithoutJump() {
        val spin = DiscSpinState()
        spin.runFrames(2_000L, playing = true)
        spin.runFrames(2_000L, playing = false)
        val retained = spin.angleDeg
        val firstFrame = spin.advance(FRAME_MS, playing = true)
        val delta = (firstFrame - retained + 360f) % 360f
        val fullSpeedFrameDelta = FRAME_MS * 360f / DiscSpinState.REVOLUTION_MS
        assertTrue("恢复第一帧应从原角度缓起", delta in 0f..fullSpeedFrameDelta)
        assertTrue(delta > 0f)
    }

    @Test
    fun rapidToggle_speedStaysContinuous() {
        val spin = DiscSpinState()
        spin.runFrames(2_000L, playing = true)
        val fullSpeed = spin.speed
        spin.advance(FRAME_MS, playing = false)
        assertTrue("刚暂停一帧转速只缓降不归零", spin.speed in (fullSpeed * 0.9f)..fullSpeed)
        val decaying = spin.speed
        spin.advance(FRAME_MS, playing = true)
        assertTrue("立刻恢复从当前转速续升", spin.speed > decaying)
    }

    @Test
    fun hugeFrameGap_clampedToOneFrame() {
        val clamped = DiscSpinState()
        val reference = DiscSpinState()
        clamped.runFrames(2_000L, playing = true)
        reference.runFrames(2_000L, playing = true)
        // 切后台回来一帧间隔再大，也只按最大单帧推进，不瞬移补转
        clamped.advance(60_000L, playing = true)
        reference.advance(DiscSpinState.MAX_FRAME_DT_MS, playing = true)
        assertEquals(reference.angleDeg, clamped.angleDeg, 0f)
        assertEquals(reference.speed, clamped.speed, 0f)
    }

    @Test
    fun angle_alwaysWithinOneRevolution() {
        val spin = DiscSpinState()
        var elapsed = 0L
        // 转过一圈以上：角度恒归一化，不无限累积
        while (elapsed < DiscSpinState.REVOLUTION_MS.toLong() * 2L) {
            val angle = spin.advance(FRAME_MS, playing = true)
            assertTrue(angle >= 0f && angle < 360f)
            elapsed += FRAME_MS
        }
    }

    private companion object {
        const val FRAME_MS = 16L
    }
}
