package com.yieyu.core.player.audio

import com.yieyu.core.domain.util.asBit

/** 头部姿态的纯数学部分（无 Android 依赖，可在纯 JVM 单测里验证）。坐标系与 Steam Audio 的监听者一致：
 * +X 右、+Y 上、−Z 前。 */
internal object HeadPoseMath {

    /** 预测提前量：约等于输出链路延迟（缓冲 + 系统混音），过大容易过冲 */
    const val PREDICT_MS = 120

    /** 俯仰/翻滚的衰减系数 */
    private const val TILT_SCALE = 0.30f

    val IDENTITY_POSE = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, -1f)

    fun multiply(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
        a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
        a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
        a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
        a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2],
    )

    fun conjugate(q: FloatArray): FloatArray = floatArrayOf(-q[0], -q[1], -q[2], q[3])

    /** Android rotation vector 是 ENU 帧（X 东、Y 北、Z 上），水平转动绕 Z；
     * 本文件其余数学是 Y-up（绕 Y 偏航）。 */
    fun remapEnuToYUp(q: FloatArray): FloatArray {
        val sign = listOf(-1f, 1f)[(q[3] >= 0f).asBit()]
        return normalize(floatArrayOf(sign * q[0], sign * q[2], -sign * q[1], sign * q[3]))
    }

    /** ENU 原始姿态 -> Y-up 相对姿态（raw · ref⁻¹ 后重映射） */
    fun relativeFromEnu(raw: FloatArray, reference: FloatArray): FloatArray =
        remapEnuToYUp(multiply(raw, conjugate(reference)))

    /** ENU 两帧之间的偏航角速度（绕 ENU Z = 重映射后的 Y） */
    fun angularVelocityYawEnu(previous: FloatArray?, current: FloatArray, seconds: Float): Float {
        val prev = previous?.takeIf { !(seconds <= 0.0005f || seconds >= 0.5f) }
            ?: return 0f
        val delta = remapEnuToYUp(multiply(current, conjugate(prev)))
        val sinHalf = kotlin.math.sqrt(kotlin.math.max(0f, 1f - delta[3] * delta[3]))
        return sinHalf.takeIf { it > 1e-4f }?.let {
            (delta[1] / it) * (2f * kotlin.math.acos(delta[3].coerceIn(-1f, 1f))) / seconds
        } ?: 0f
    }

    fun normalize(q: FloatArray): FloatArray {
        val length = kotlin.math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        return length.takeIf { !(it < 1e-6f) }?.let {
            floatArrayOf(q[0] / it, q[1] / it, q[2] / it, q[3] / it)
        } ?: floatArrayOf(0f, 0f, 0f, 1f)
    }

    /** 从单位四元数向 identity 插值 factor：用来衰减抬头/歪头 */
    fun nlerpIdentity(q: FloatArray, factor: Float): FloatArray = normalize(
        floatArrayOf(q[0] * factor, q[1] * factor, q[2] * factor, 1f + (q[3] - 1f) * factor),
    )

    /** 由四元数得到 right / up / ahead 三个基向量（ahead = -back） */
    fun basis(q: FloatArray): FloatArray {
        val x = q[0]
        val y = q[1]
        val z = q[2]
        val w = q[3]
        val xx = x * x
        val yy = y * y
        val zz = z * z
        val xy = x * y
        val xz = x * z
        val yz = y * z
        val wx = w * x
        val wy = w * y
        val wz = w * z
        val r00 = 1f - 2f * (yy + zz)
        val r10 = 2f * (xy + wz)
        val r20 = 2f * (xz - wy)
        val r01 = 2f * (xy - wz)
        val r11 = 1f - 2f * (xx + zz)
        val r21 = 2f * (yz + wx)
        val r02 = 2f * (xz + wy)
        val r12 = 2f * (yz - wx)
        val r22 = 1f - 2f * (xx + yy)
        return floatArrayOf(
            r00, r10, r20,
            r01, r11, r21,
            -r02, -r12, -r22,
        )
    }

    /** 由"相对参考姿态"的四元数算出最终姿态矩阵。 */
    fun poseFromRelative(relative: FloatArray, omegaY: Float): HeadPose {
        var yaw = 2.0 * kotlin.math.atan2(relative[1].toDouble(), relative[3].toDouble())
        yaw += ((yaw < -Math.PI).asBit() - (yaw > Math.PI).asBit()) * 2.0 * Math.PI
        val predict = (omegaY * (PREDICT_MS / 1000f) * 0.75f).toDouble()
        val predictedYaw = yaw + predict.coerceIn(-0.6, 0.6)

        val yawQuat = floatArrayOf(0f, kotlin.math.sin(yaw / 2.0).toFloat(), 0f, kotlin.math.cos(yaw / 2.0).toFloat())
        val residual = normalize(multiply(conjugate(yawQuat), relative))
        val tilt = nlerpIdentity(residual, TILT_SCALE)
        val predictedYawQuat = floatArrayOf(
            0f,
            kotlin.math.sin(predictedYaw / 2.0).toFloat(),
            0f,
            kotlin.math.cos(predictedYaw / 2.0).toFloat(),
        )
        val combined = normalize(multiply(predictedYawQuat, tilt))
        return HeadPose(
            basis = basis(combined),
            yawDegrees = Math.toDegrees(predictedYaw).toFloat(),
            predictionDegrees = Math.toDegrees(predict).toFloat(),
        )
    }

    /** 相邻两帧之间的绕 Y 角速度（rad/s）；样本太近/太远返回 0 */
    fun angularVelocityY(previous: FloatArray?, current: FloatArray, seconds: Float): Float {
        val prev = previous?.takeIf { !(seconds <= 0.0005f || seconds >= 0.5f) }
            ?: return 0f
        val delta = normalize(multiply(current, conjugate(prev)))
        // 统一到 w ≥ 0 的半球，避免同一次转动算出相反的符号
        val sign = listOf(-1f, 1f)[(delta[3] >= 0f).asBit()]
        val d3 = sign * delta[3]
        val sinHalf = kotlin.math.sqrt(kotlin.math.max(0f, 1f - d3 * d3))
        return sinHalf.takeIf { it > 1e-4f }?.let {
            (sign * delta[1] / it) *
                (2f * kotlin.math.acos(d3.coerceIn(-1f, 1f))) / seconds
        } ?: 0f
    }

    /** 一次姿态结果 */
    data class HeadPose(
        val basis: FloatArray,
        val yawDegrees: Float,
        val predictionDegrees: Float,
    )
}
