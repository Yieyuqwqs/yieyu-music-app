package com.yieyu.core.domain.model

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A 线纯逻辑单测：摇一摇防误触 / 耳机在位 / 挥手帧差 / 变速曲线 */
class GestureTempoTest {

    // ------------------------------------------------------------ 摇一摇

    private class ShakeFeeder(
        val detector: ShakeSkipDetector = ShakeSkipDetector(ShakeSensitivity.MEDIUM),
    ) {
        var nowMs = 0L
        var fires = 0

        fun step(x: Float, y: Float, z: Float) {
            nowMs += STEP_MS
            if (detector.onSample(nowMs, x, y, z)) fires++
        }

        fun quiet(durationMs: Long) {
            var elapsed = 0L
            while (elapsed < durationMs) {
                step(0f, 0f, GRAVITY)
                elapsed += STEP_MS
            }
        }

        /** 一次摆动峰：x 向冲量，峰值 [peak]，约 60ms 宽后回落 */
        fun swing(peak: Float, sign: Float) {
            for (ratio in floatArrayOf(0.5f, 0.85f, 1f, 0.85f, 0.5f, 0.2f)) {
                step(sign * peak * ratio, 0f, GRAVITY)
            }
            step(0f, 0f, GRAVITY)
            step(0f, 0f, GRAVITY)
        }

        fun shake(peak: Float = 20f) {
            swing(peak, 1f)
            swing(peak, -1f)
            swing(peak, 1f)
            quiet(300)
        }

        companion object {
            const val STEP_MS = 10L
            const val GRAVITY = 9.81f
        }
    }

    @Test
    fun shake_threeAlternatingSwings_firesOnce() {
        val feeder = ShakeFeeder()
        feeder.quiet(1_000)
        feeder.shake()
        assertEquals(1, feeder.fires)
    }

    @Test
    fun shake_cooldownPreventsDoubleFire() {
        val feeder = ShakeFeeder()
        feeder.quiet(1_000)
        feeder.shake()
        feeder.shake()
        assertEquals(1, feeder.fires)
    }

    @Test
    fun walking_doesNotFire() {
        val feeder = ShakeFeeder()
        // 走路：1.8Hz 正弦摆动，峰值约 4 m/s²，持续 6 秒
        var t = 0L
        while (t < 6_000L) {
            val phase = 2 * PI * 1.8 * t / 1_000.0
            feeder.step(
                (2.5 * sin(phase)).toFloat(),
                0f,
                ShakeFeeder.GRAVITY + (4.0 * sin(phase + 0.6)).toFloat(),
            )
            t += ShakeFeeder.STEP_MS
        }
        assertEquals(0, feeder.fires)
    }

    @Test
    fun putOnTable_singleBumpDoesNotFire() {
        val feeder = ShakeFeeder()
        feeder.quiet(1_000)
        feeder.swing(22f, -1f) // 放桌顿挫
        feeder.swing(6f, 1f) // 弱回弹，低于门槛
        feeder.quiet(1_500)
        assertEquals(0, feeder.fires)
    }

    @Test
    fun sameDirectionBumps_doNotFire() {
        val feeder = ShakeFeeder()
        feeder.quiet(1_000)
        repeat(3) { feeder.swing(20f, 1f) } // 同向三次撞击不是往复摇
        feeder.quiet(500)
        assertEquals(0, feeder.fires)
    }

    @Test
    fun sensitivity_lowNeedsHarderShake() {
        val gentle = ShakeFeeder(ShakeSkipDetector(ShakeSensitivity.LOW))
        gentle.quiet(1_000)
        gentle.shake(peak = 15f)
        assertEquals(0, gentle.fires)

        val hard = ShakeFeeder(ShakeSkipDetector(ShakeSensitivity.LOW))
        hard.quiet(1_000)
        hard.shake(peak = 24f)
        assertEquals(1, hard.fires)
    }

    // ------------------------------------------------------------ 耳机在位

    @Test
    fun earPresence_disconnectPausesReconnectResumes() {
        val logic = EarPresenceLogic()
        // 冷启动观测到耳机在位：不动作
        assertEquals(
            EarPresenceLogic.Action.NONE,
            logic.onRouteObserved(0L, present = true, isPlaying = true, msSincePlaying = 0L),
        )
        // 耳机消失：去抖未满不动作，tick 到期暂停
        assertEquals(
            EarPresenceLogic.Action.NONE,
            logic.onRouteObserved(1_000L, present = false, isPlaying = true, msSincePlaying = 0L),
        )
        assertEquals(
            EarPresenceLogic.Action.PAUSE,
            logic.tick(1_900L, isPlaying = true, msSincePlaying = 0L),
        )
        // 耳机回来：去抖后自动续播
        logic.onRouteObserved(5_000L, present = true, isPlaying = false, msSincePlaying = 3_000L)
        assertEquals(
            EarPresenceLogic.Action.RESUME,
            logic.tick(5_900L, isPlaying = false, msSincePlaying = 4_000L),
        )
    }

    @Test
    fun earPresence_noisyAlreadyPaused_stillResumes() {
        val logic = EarPresenceLogic()
        logic.onRouteObserved(0L, present = true, isPlaying = true, msSincePlaying = 0L)
        // 系统 noisy 抢先暂停：isPlaying=false 但刚停 500ms
        logic.onRouteObserved(1_000L, present = false, isPlaying = false, msSincePlaying = 500L)
        assertEquals(
            EarPresenceLogic.Action.PAUSE,
            logic.tick(1_900L, isPlaying = false, msSincePlaying = 1_400L),
        )
        assertTrue(logic.autoPaused)
    }

    @Test
    fun earPresence_manualPauseCancelsResume() {
        val logic = EarPresenceLogic()
        logic.onRouteObserved(0L, present = true, isPlaying = true, msSincePlaying = 0L)
        logic.onRouteObserved(1_000L, present = false, isPlaying = true, msSincePlaying = 0L)
        logic.tick(1_900L, isPlaying = true, msSincePlaying = 0L)
        logic.onManualPause()
        logic.onRouteObserved(5_000L, present = true, isPlaying = false, msSincePlaying = 3_000L)
        assertEquals(
            EarPresenceLogic.Action.NONE,
            logic.tick(5_900L, isPlaying = false, msSincePlaying = 4_000L),
        )
    }

    @Test
    fun earPresence_manualPauseThenDisconnect_noNoisyGraceResume() {
        // 先手动暂停、几秒内拔耳机：停播在 noisy 宽限内，
        // 但手动暂停压掉宽限——不记续播资格，重连不擅自响
        val logic = EarPresenceLogic()
        logic.onRouteObserved(0L, present = true, isPlaying = true, msSincePlaying = 0L)
        logic.onManualPause()
        logic.onRouteObserved(1_000L, present = false, isPlaying = false, msSincePlaying = 500L)
        assertEquals(
            EarPresenceLogic.Action.NONE,
            logic.tick(1_900L, isPlaying = false, msSincePlaying = 1_400L),
        )
        assertEquals(false, logic.autoPaused)
        logic.onRouteObserved(5_000L, present = true, isPlaying = false, msSincePlaying = 4_500L)
        assertEquals(
            EarPresenceLogic.Action.NONE,
            logic.tick(5_900L, isPlaying = false, msSincePlaying = 5_400L),
        )
    }

    @Test
    fun earPresence_manualPauseThenPlayAgain_disconnectStillAutoPauses() {
        // 手动暂停的抑制只压 noisy 宽限：又自己播起来、播着拔耳机，
        // 照常自动暂停并记续播资格
        val logic = EarPresenceLogic()
        logic.onRouteObserved(0L, present = true, isPlaying = true, msSincePlaying = 0L)
        logic.onManualPause()
        logic.onManualPlay()
        logic.onRouteObserved(2_000L, present = false, isPlaying = true, msSincePlaying = 0L)
        assertEquals(
            EarPresenceLogic.Action.PAUSE,
            logic.tick(2_900L, isPlaying = true, msSincePlaying = 0L),
        )
        assertTrue(logic.autoPaused)
    }

    @Test
    fun earPresence_flappingRoute_doesNotPause() {
        val logic = EarPresenceLogic()
        logic.onRouteObserved(0L, present = true, isPlaying = true, msSincePlaying = 0L)
        // 蓝牙抖动：消失 300ms 又回来，去抖挡住
        logic.onRouteObserved(1_000L, present = false, isPlaying = true, msSincePlaying = 0L)
        logic.onRouteObserved(1_300L, present = true, isPlaying = true, msSincePlaying = 0L)
        assertEquals(
            EarPresenceLogic.Action.NONE,
            logic.tick(3_000L, isPlaying = true, msSincePlaying = 0L),
        )
    }

    @Test
    fun earPresence_pausedLongBeforeDisconnect_noAutoResume() {
        val logic = EarPresenceLogic()
        logic.onRouteObserved(0L, present = true, isPlaying = false, msSincePlaying = 60_000L)
        logic.onRouteObserved(1_000L, present = false, isPlaying = false, msSincePlaying = 61_000L)
        assertEquals(
            EarPresenceLogic.Action.NONE,
            logic.tick(1_900L, isPlaying = false, msSincePlaying = 62_000L),
        )
    }

    // ------------------------------------------------------------ 隔空挥手

    private fun frameWithBlock(blockCenterX: Int): IntArray {
        val width = 64
        val height = 48
        val frame = IntArray(width * height) { 100 }
        for (y in 14 until 34) {
            for (x in (blockCenterX - 6)..(blockCenterX + 6)) {
                if (x in 0 until width) frame[y * width + x] = 220
            }
        }
        return frame
    }

    @Test
    fun wave_leftToRight_detected() {
        val detector = WaveGestureDetector()
        var result: WaveDirection? = null
        var now = 0L
        for (centerX in listOf(8, 16, 24, 32, 40, 48, 56)) {
            now += 100L
            result = detector.onFrame(now, frameWithBlock(centerX), 64, 48)
                ?: result
        }
        assertEquals(WaveDirection.LEFT_TO_RIGHT, result)
    }

    @Test
    fun wave_rightToLeft_detected() {
        val detector = WaveGestureDetector()
        var result: WaveDirection? = null
        var now = 0L
        for (centerX in listOf(56, 48, 40, 32, 24, 16, 8)) {
            now += 100L
            result = detector.onFrame(now, frameWithBlock(centerX), 64, 48)
                ?: result
        }
        assertEquals(WaveDirection.RIGHT_TO_LEFT, result)
    }

    @Test
    fun wave_staticScene_noTrigger() {
        val detector = WaveGestureDetector()
        var now = 0L
        repeat(20) {
            now += 100L
            assertNull(detector.onFrame(now, frameWithBlock(32), 64, 48))
        }
    }

    @Test
    fun wave_lightChangeWholeFrame_noTrigger() {
        val detector = WaveGestureDetector()
        var now = 0L
        // 整屏亮度跳变（开灯）：运动占比过高，作废
        for (level in listOf(60, 200, 60, 200, 60, 200)) {
            now += 100L
            val frame = IntArray(64 * 48) { level }
            assertNull(detector.onFrame(now, frame, 64, 48))
        }
    }

    @Test
    fun wave_wiggleInPlace_noTrigger() {
        val detector = WaveGestureDetector()
        var now = 0L
        // 中区原地晃：质心不到对侧区
        for (centerX in listOf(26, 34, 26, 34, 26, 34, 26, 34)) {
            now += 100L
            assertNull(detector.onFrame(now, frameWithBlock(centerX), 64, 48))
        }
    }

    // ------------------------------------------------------------ 变速训练

    @Test
    fun tempoRamp_endpointsAndMidpoint() {
        val plan = TempoRampPlan(fromSpeed = 0.8f, toSpeed = 1.2f, durationMs = 60_000L)
        assertEquals(0.8f, plan.speedAt(0L), 0.001f)
        assertEquals(1.0f, plan.speedAt(30_000L), 0.001f) // smoothstep 中点
        assertEquals(1.2f, plan.speedAt(60_000L), 0.001f)
        assertEquals(1.2f, plan.speedAt(90_000L), 0.001f) // 到点保持
        assertTrue(plan.isDone(60_000L))
        assertEquals(0.5f, plan.progressAt(30_000L), 0.001f)
    }

    @Test
    fun tempoRamp_monotonicAndClamped() {
        val plan = TempoRampPlan(fromSpeed = 0.1f, toSpeed = 3f, durationMs = 1L)
        val normalized = plan.normalized()
        assertEquals(TempoRampPlan.MIN_SPEED, normalized.fromSpeed, 0.001f)
        assertEquals(TempoRampPlan.MAX_SPEED, normalized.toSpeed, 0.001f)
        assertEquals(TempoRampPlan.MIN_DURATION_MS, normalized.durationMs)

        val ramp = TempoRampPlan(0.7f, 1.4f, 120_000L)
        var previous = ramp.speedAt(0L)
        for (elapsed in 5_000L..120_000L step 5_000L) {
            val speed = ramp.speedAt(elapsed)
            assertTrue(speed >= previous)
            previous = speed
        }
    }

    @Test
    fun gestureSettingsCodec_roundTripAndDirtyInput() {
        val settings = GestureSettings(
            shakeEnabled = true,
            shakeSensitivity = ShakeSensitivity.HIGH,
            earPresenceEnabled = true,
            airGestureEnabled = false,
            tempoFromSpeed = 0.7f,
            tempoToSpeed = 1.3f,
            tempoDurationMinutes = 5,
        )
        assertEquals(
            settings,
            GestureSettingsCodec.decode(GestureSettingsCodec.encode(settings)),
        )
        // 脏备份：未知键忽略、非法值回默认/钳制，不崩
        val dirty = GestureSettingsCodec.decode(
            "shake=yes\ntempo_from=NaN\ntempo_minutes=999\nunknown=1",
        )
        assertEquals(false, dirty.shakeEnabled)
        assertEquals(0.8f, dirty.tempoFromSpeed, 0.001f)
        assertEquals(30, dirty.tempoDurationMinutes)
        assertEquals(GestureSettings(), GestureSettingsCodec.decode(null))
    }
}
