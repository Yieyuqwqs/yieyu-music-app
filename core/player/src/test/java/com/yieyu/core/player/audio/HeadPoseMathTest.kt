package com.yieyu.core.player.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * 头部姿态数学的纯 JVM 单测（不碰 SensorManager）。
 *
 * 这几条把最容易搞反的地方钉住：
 * 1. 没有转动 → 必须等于标准朝前姿态（right=+X, up=+Y, ahead=−Z）
 * 2. 绕 Y 转 90° → ahead 转向 ±X，偏航角读数约 90°
 * 3. 抬头只按 30% 生效（否则手机稍一倾斜声场就飞）
 * 4. 角速度：静止为 0，转动时符号与大小对得上
 */
class HeadPoseMathTest {

    private fun yawQuat(degrees: Double): FloatArray {
        val half = Math.toRadians(degrees) / 2.0
        return floatArrayOf(0f, sin(half).toFloat(), 0f, cos(half).toFloat())
    }

    @Test
    fun identityRelative_keepsForwardPose() {
        val pose = HeadPoseMath.poseFromRelative(floatArrayOf(0f, 0f, 0f, 1f), 0f)
        assertArrayEquals(HeadPoseMath.IDENTITY_POSE, pose.basis, 1e-5f)
    }

    @Test
    fun yawNinety_movesAheadToTheSide() {
        val pose = HeadPoseMath.poseFromRelative(yawQuat(90.0), 0f)
        val basis = pose.basis
        assertTrue("转了 90° 之后 ahead 不该还朝前（z=${basis[8]}）", kotlin.math.abs(basis[8]) < 0.1f)
        assertEquals("ahead 应转向 ±X", 1f, kotlin.math.abs(basis[6]), 0.1f)
        assertEquals("偏航角应约为 90°", 90f, kotlin.math.abs(pose.yawDegrees), 1f)
    }

    @Test
    fun tiltIsAttenuatedToThirtyPercent() {
        val half = Math.toRadians(60.0) / 2.0
        val pitch = floatArrayOf(sin(half).toFloat(), 0f, 0f, cos(half).toFloat())
        val pose = HeadPoseMath.poseFromRelative(pitch, 0f)
        val aheadY = pose.basis[7]
        assertTrue("抬头被衰减后 aheadY 应落在 (0.05, 0.6)，实际 ${aheadY}", aheadY > 0.05f && aheadY < 0.6f)

    }

    @Test
    fun angularVelocity_zeroWhenStill() {
        val q = yawQuat(30.0)
        assertEquals(0f, HeadPoseMath.angularVelocityY(q, q, 0.02f), 1e-4f)
    }

    @Test
    fun angularVelocity_signFollowsRotation() {
        val omega = HeadPoseMath.angularVelocityY(yawQuat(0.0), yawQuat(10.0), 0.02f)
        // 20ms 内转 10° ≈ 8.7 rad/s
        assertEquals(8.7f, omega, 0.5f)
    }

    @Test
    fun enuYawNinety_mapsToYUpYaw() {
        // Android ENU：水平转动绕 Z。绕 Z 转 90° 的相对四元数重映射后应是 yaw≈90°
        val half = Math.toRadians(90.0) / 2.0
        val enu = floatArrayOf(0f, 0f, sin(half).toFloat(), cos(half).toFloat())
        val relative = HeadPoseMath.relativeFromEnu(enu, floatArrayOf(0f, 0f, 0f, 1f))
        val pose = HeadPoseMath.poseFromRelative(relative, 0f)
        assertEquals(90f, kotlin.math.abs(pose.yawDegrees), 1f)
        assertTrue(kotlin.math.abs(pose.basis[8]) < 0.1f)
    }

    @Test
    fun predictionIsZeroWhenStill() {
        val pose = HeadPoseMath.poseFromRelative(floatArrayOf(0f, 0f, 0f, 1f), 0f)
        assertEquals(0f, pose.predictionDegrees, 1e-4f)
    }
}
