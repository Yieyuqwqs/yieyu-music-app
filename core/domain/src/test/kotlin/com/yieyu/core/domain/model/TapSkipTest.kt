package com.yieyu.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 双敲检测单测：合成加速度波形验证「真双敲触发、走路/放桌子不触发」。
 * 采样 10ms 一帧，重力 (0,0,9.81)，敲击冲量加在 z 轴。
 */
class TapSkipTest {

    private class Feeder(
        val detector: TapSkipDetector = TapSkipDetector(TapSensitivity.MEDIUM),
    ) {
        var nowMs = 0L
        var fires = 0

        /** 安静采样 [durationMs]（只有重力） */
        fun quiet(durationMs: Long) {
            var elapsed = 0L
            while (elapsed < durationMs) {
                step(0f, 0f, GRAVITY)
                elapsed += STEP_MS
            }
        }

        /** 一次敲击冲量：峰值 [peak]（z 向），约 40ms 宽 */
        fun tap(peak: Float = 14f, sign: Float = 1f) {
            step(0f, 0f, GRAVITY + sign * peak * 0.6f)
            step(0f, 0f, GRAVITY + sign * peak)
            step(0f, 0f, GRAVITY + sign * peak * 0.5f)
            step(0f, 0f, GRAVITY)
        }

        fun step(x: Float, y: Float, z: Float) {
            nowMs += STEP_MS
            if (detector.onSample(nowMs, x, y, z)) fires++
        }

        companion object {
            const val STEP_MS = 10L
            const val GRAVITY = 9.81f
        }
    }

    @Test
    fun doubleTap_firesOnce() {
        val feeder = Feeder()
        feeder.quiet(1_500)
        feeder.tap()
        feeder.quiet(260)
        feeder.tap()
        feeder.quiet(300)
        assertEquals(1, feeder.fires)
    }

    @Test
    fun singleTap_doesNotFire() {
        val feeder = Feeder()
        feeder.quiet(1_500)
        feeder.tap()
        feeder.quiet(1_500)
        assertEquals(0, feeder.fires)
    }

    @Test
    fun tripleTap_firesOnceDueToCooldown() {
        val feeder = Feeder()
        feeder.quiet(1_500)
        feeder.tap()
        feeder.quiet(260)
        feeder.tap()
        feeder.quiet(260)
        feeder.tap()
        feeder.quiet(400)
        assertEquals(1, feeder.fires)
    }

    @Test
    fun walking_doesNotFire() {
        // 走路：2Hz 正弦摆动，幅值超过敲击门槛，持续 4 秒
        val feeder = Feeder()
        feeder.quiet(1_500)
        var t = 0L
        while (t < 4_000L) {
            val phase = 2.0 * Math.PI * 2.0 * t / 1_000.0
            val swing = (kotlin.math.sin(phase) * 9.0).toFloat()
            feeder.step(swing * 0.6f, 0f, Feeder.GRAVITY + swing * 0.8f)
            t += Feeder.STEP_MS
        }
        feeder.quiet(500)
        assertEquals(0, feeder.fires)
    }

    @Test
    fun putOnTable_singleThudWithWeakBounce_doesNotFire() {
        // 放桌子：一次顿挫 + 80ms 后弱回弹（力度与间隔都不合双敲形态）
        val feeder = Feeder()
        feeder.quiet(1_500)
        feeder.tap(peak = 16f)
        feeder.quiet(80)
        feeder.tap(peak = 5f)
        feeder.quiet(1_000)
        assertEquals(0, feeder.fires)
    }

    @Test
    fun oppositeDirectionTaps_doNotFire() {
        // 两下方向相反（比如翻手机的两次顿挫）不算双敲
        val feeder = Feeder()
        feeder.quiet(1_500)
        feeder.tap(sign = 1f)
        feeder.quiet(260)
        feeder.tap(sign = -1f)
        feeder.quiet(500)
        assertEquals(0, feeder.fires)
    }

    @Test
    fun slowTwoTouches_doNotFire() {
        // 间隔太久（>500ms）是两次独立触碰
        val feeder = Feeder()
        feeder.quiet(1_500)
        feeder.tap()
        feeder.quiet(900)
        feeder.tap()
        feeder.quiet(500)
        assertEquals(0, feeder.fires)
    }

    @Test
    fun sustainedPush_doesNotFire() {
        // 持续推挤：幅值超门槛但峰很宽（>160ms 不回落）
        val feeder = Feeder()
        feeder.quiet(1_500)
        repeat(2) {
            repeat(40) { feeder.step(0f, 0f, Feeder.GRAVITY + 11f) }
            feeder.quiet(300)
        }
        assertEquals(0, feeder.fires)
    }

    @Test
    fun tapRightAfterStart_doesNotFireWithoutQuietHistory() {
        // 刚开传感器还没有安静历史：不认（防口袋里误触）
        val feeder = Feeder()
        feeder.quiet(200)
        feeder.tap()
        feeder.quiet(260)
        feeder.tap()
        feeder.quiet(400)
        assertEquals(0, feeder.fires)
    }

    @Test
    fun sensitivity_lowNeedsHarderTap() {
        val gentle = Feeder(TapSkipDetector(TapSensitivity.LOW))
        gentle.quiet(1_500)
        gentle.tap(peak = 8f)
        gentle.quiet(260)
        gentle.tap(peak = 8f)
        gentle.quiet(400)
        assertEquals(0, gentle.fires)

        val hard = Feeder(TapSkipDetector(TapSensitivity.LOW))
        hard.quiet(1_500)
        hard.tap(peak = 16f)
        hard.quiet(260)
        hard.tap(peak = 16f)
        hard.quiet(400)
        assertEquals(1, hard.fires)
    }

    @Test
    fun sensitivity_highCatchesGentleTap() {
        val feeder = Feeder(TapSkipDetector(TapSensitivity.HIGH))
        feeder.quiet(1_500)
        feeder.tap(peak = 7f)
        feeder.quiet(260)
        feeder.tap(peak = 7f)
        feeder.quiet(400)
        assertTrue(feeder.fires == 1)
        assertFalse(feeder.fires > 1)
    }
}
