package com.yieyu.core.player.audio

/**
 * 头部姿态的纯数学部分（无 Android 依赖，可在纯 JVM 单测里验证）。
 *
 * 坐标系与 Steam Audio 的监听者一致：**+X 右、+Y 上、−Z 前**。
 * 输出的 9 个数顺序是 right(3) + up(3) + ahead(3)。
 *
 * 移植自老项目 `HeadTracker.java` 的四元数部分，数学一字未改：
 * 1. 以"开启那一刻"为参考姿态，只输出**相对转动**——手机怎么拿着都不影响；
 * 2. 水平（绕 Y）全量跟随，抬头/歪头衰减到 30%（手机倾斜和真实点头关系弱）；
 * 3. 用相邻两帧估角速度并外推 [PREDICT_MS]，抵消输出缓冲带来的延迟。
 */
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

    /**
     * Android rotation vector 是 ENU 帧（X 东、Y 北、Z 上），水平转动绕 Z；
     * 本文件其余数学是 Y-up（绕 Y 偏航）。相对四元数进 poseFromRelative 前
     * 必须重映射 (x,y,z,w) -> (x,z,-y,w)，否则真实 yaw 被当 tilt 衰减成 roll。
     * 同时统一到 w>=0 半球，传感器符号翻转时不跳变。
     */
    fun remapEnuToYUp(q: FloatArray): FloatArray {
        val sign = if (q[3] < 0f) -1f else 1f
        return normalize(floatArrayOf(sign * q[0], sign * q[2], -sign * q[1], sign * q[3]))
    }

    /** ENU 原始姿态 -> Y-up 相对姿态（raw · ref⁻¹ 后重映射） */
    fun relativeFromEnu(raw: FloatArray, reference: FloatArray): FloatArray =
        remapEnuToYUp(multiply(raw, conjugate(reference)))

    /** ENU 两帧之间的偏航角速度（绕 ENU Z = 重映射后的 Y） */
    fun angularVelocityYawEnu(previous: FloatArray?, current: FloatArray, seconds: Float): Float {
        if (previous == null) return 0f
        if (seconds <= 0.0005f || seconds >= 0.5f) return 0f
        val delta = remapEnuToYUp(multiply(current, conjugate(previous)))
        val sinHalf = kotlin.math.sqrt(kotlin.math.max(0f, 1f - delta[3] * delta[3]))
        if (sinHalf <= 1e-4f) return 0f
        val angle = 2f * kotlin.math.acos(delta[3].coerceIn(-1f, 1f))
        return (delta[1] / sinHalf) * angle / seconds
    }

    fun normalize(q: FloatArray): FloatArray {
        val length = kotlin.math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        if (length < 1e-6f) return floatArrayOf(0f, 0f, 0f, 1f)
        return floatArrayOf(q[0] / length, q[1] / length, q[2] / length, q[3] / length)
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

    /**
     * 由"相对参考姿态"的四元数算出**最终**姿态矩阵。
     *
     * @param relative 相对参考姿态的转动（q_now · q_ref⁻¹）
     * @param omegaY   绕 Y 的角速度（rad/s），用于预测
     * @return 9 元素 right/up/ahead
     */
    fun poseFromRelative(relative: FloatArray, omegaY: Float): HeadPose {
        var yaw = 2.0 * kotlin.math.atan2(relative[1].toDouble(), relative[3].toDouble())
        if (yaw > Math.PI) yaw -= 2.0 * Math.PI else if (yaw < -Math.PI) yaw += 2.0 * Math.PI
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
        if (previous == null) return 0f
        if (seconds <= 0.0005f || seconds >= 0.5f) return 0f
        val delta = normalize(multiply(current, conjugate(previous)))
        // 统一到 w ≥ 0 的半球，避免同一次转动算出相反的符号
        val d0 = if (delta[3] < 0f) -delta[0] else delta[0]
        val d1 = if (delta[3] < 0f) -delta[1] else delta[1]
        val d2 = if (delta[3] < 0f) -delta[2] else delta[2]
        val d3 = if (delta[3] < 0f) -delta[3] else delta[3]
        val sinHalf = kotlin.math.sqrt(kotlin.math.max(0f, 1f - d3 * d3))
        if (sinHalf <= 1e-4f) return 0f
        val angle = 2f * kotlin.math.acos(d3.coerceIn(-1f, 1f))
        return (d1 / sinHalf) * angle / seconds
    }

    /** 一次姿态结果 */
    data class HeadPose(
        val basis: FloatArray,
        val yawDegrees: Float,
        val predictionDegrees: Float,
    )
}
