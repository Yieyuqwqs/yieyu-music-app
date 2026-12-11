package com.yieyu.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class HeadTrackingTest {

    @Test
    fun yawFromQuaternion_quarterTurn() {
        // 绕 +Y 转 +90°：q = (0, sin45°, 0, cos45°)
        val s = sin(PI / 4).toFloat()
        val c = cos(PI / 4).toFloat()
        assertEquals(
            (PI / 2).toFloat(),
            HeadTrackingLogic.yawFromYUpQuaternion(0f, s, 0f, c),
            0.001f,
        )
        assertEquals(
            0f,
            HeadTrackingLogic.yawFromYUpQuaternion(0f, 0f, 0f, 1f),
            0.001f,
        )
        // NaN 不把声场甩飞
        assertEquals(
            0f,
            HeadTrackingLogic.yawFromYUpQuaternion(Float.NaN, 0f, 0f, 1f),
            0.001f,
        )
    }

    @Test
    fun sensorYaw_signConvention_rightTurnPositive() {
        // 传感器层向右转上报负角（ENU 重映射约定），本层向右为正
        assertEquals(
            (PI / 2).toFloat(),
            HeadTrackingLogic.headYawRadFromSensorYawDegrees(-90f),
            0.001f,
        )
        assertEquals(
            (-PI / 2).toFloat(),
            HeadTrackingLogic.headYawRadFromSensorYawDegrees(90f),
            0.001f,
        )
    }

    @Test
    fun calibrationOffset_recenters() {
        val raw = 1.2f
        // 回正：以当前原始偏航为偏移，相对偏航归零
        assertEquals(0f, HeadTrackingLogic.relativeYaw(raw, raw), 0.001f)
        // 回正后再右转 0.3，相对偏航就是 0.3
        assertEquals(
            0.3f,
            HeadTrackingLogic.relativeYaw(raw + 0.3f, raw),
            0.001f,
        )
        // 跨 ±π 环绕走最短弧
        assertEquals(
            0.2f,
            HeadTrackingLogic.relativeYaw(-PI.toFloat() + 0.1f, PI.toFloat() - 0.1f),
            0.001f,
        )
    }

    @Test
    fun smoother_convergesAndIgnoresBadFrames() {
        val smoother = YawSmoother(tauMs = 90f)
        var value = 0f
        // 50Hz 喂恒定目标 1.0 rad，1 秒后应基本收敛
        repeat(50) { value = smoother.update(1f, 20f) }
        assertEquals(1f, value, 0.01f)
        // 坏帧不污染
        assertEquals(value, smoother.update(Float.NaN, 20f), 0.001f)
        assertEquals(value, smoother.update(0f, 0f), 0.001f)
        // 单帧大跳变只走一小步（防抖）
        val jump = YawSmoother(tauMs = 90f)
        val first = jump.update(1f, 20f)
        assertTrue(first in 0.1f..0.35f)
    }

    @Test
    fun turnRight_sourceMovesLeft_staysInPlace() {
        // 锚点正前方，头右转 90° → 声源相对到正左
        val result = HeadTrackingLogic.solveSpatialChain(
            manualEnabled = false, manualX = 0f, manualY = 0f,
            headTrackingEnabled = true,
            headYawRad = (PI / 2).toFloat(), sensitivity = 1f,
            personalHrtfOwnsBinaural = false,
        )
        assertTrue(result.relativeX < -0.6f)
        assertEquals(0f, result.relativeY, 0.01f)
        assertTrue(result.params.rightGain < result.params.leftGain)
        assertTrue(result.params.rightDelayMs > 0f)
    }

    @Test
    fun calibratedFront_isTransparent() {
        // 没手动定位 + 头追刚校准（偏航 0）= 逐参数中性，可字节直通
        val result = HeadTrackingLogic.solveSpatialChain(
            manualEnabled = false, manualX = 0f, manualY = 0f,
            headTrackingEnabled = true,
            headYawRad = 0f, sensitivity = 1f,
            personalHrtfOwnsBinaural = false,
        )
        assertTrue(result.params.isTransparent)
    }

    @Test
    fun manualAnchor_rotatesAroundHead_levelAnchored() {
        // 手动锚点左前方；不转头时与纯手动参数一致（电平锚定 scale=1）
        val still = HeadTrackingLogic.solveSpatialChain(
            manualEnabled = true, manualX = -0.8f, manualY = 0.4f,
            headTrackingEnabled = true, headYawRad = 0f, sensitivity = 1f,
            personalHrtfOwnsBinaural = false,
        )
        val manualOnly = SpatialPlacementLogic.params(-0.8f, 0.4f)
        assertEquals(manualOnly.leftGain, still.params.leftGain, 0.001f)
        assertEquals(manualOnly.rightGain, still.params.rightGain, 0.001f)
        // 头左转 180°：声源相对到右后方，半径不变
        val turned = HeadTrackingLogic.solveSpatialChain(
            manualEnabled = true, manualX = -0.8f, manualY = 0.4f,
            headTrackingEnabled = true,
            headYawRad = -PI.toFloat(), sensitivity = 1f,
            personalHrtfOwnsBinaural = false,
        )
        assertEquals(0.8f, turned.relativeX, 0.01f)
        assertEquals(-0.4f, turned.relativeY, 0.01f)
        // 灵敏度 0.5：转 90° 只反转 45°
        val half = HeadTrackingLogic.relativePlacement(
            0f, 1f, (PI / 2).toFloat(), sensitivity = 0.5f,
        )
        assertEquals(-sin(PI / 4).toFloat(), half.first, 0.001f)
        assertEquals(cos(PI / 4).toFloat(), half.second, 0.001f)
    }

    @Test
    fun bothOff_transparent_andPersonalHrtfStripsItdShadow() {
        val off = HeadTrackingLogic.solveSpatialChain(
            manualEnabled = false, manualX = 0.8f, manualY = 0.4f,
            headTrackingEnabled = false, headYawRad = 1f, sensitivity = 1f,
            personalHrtfOwnsBinaural = false,
        )
        assertTrue(off.params.isTransparent)
        assertEquals(0f, off.azimuthRad, 0.001f)

        // 个人 HRTF 独占 ITD/头影时，空间参数延时与低通剥成中性，声像保留
        val owned = HeadTrackingLogic.solveSpatialChain(
            manualEnabled = true, manualX = 0.8f, manualY = 0.4f,
            headTrackingEnabled = false, headYawRad = 0f, sensitivity = 1f,
            personalHrtfOwnsBinaural = true,
        )
        assertEquals(0f, owned.params.leftDelayMs, 0.001f)
        assertEquals(1f, owned.params.leftLowpass, 0.001f)
        assertTrue(owned.params.rightGain > owned.params.leftGain)
        assertTrue(owned.azimuthRad > 0f) // 声源在右，喂给个人 HRTF
    }
}
