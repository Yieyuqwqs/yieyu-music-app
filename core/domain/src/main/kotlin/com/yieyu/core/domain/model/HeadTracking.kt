package com.yieyu.core.domain.model

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin

/**
 * 头部追踪空间音频的纯数学（无 Android 依赖，JVM 单测可验）。
 *
 * 叠加关系（根因式定义，不打补丁）：手动声场位置是**世界坐标里的声源锚点**，
 * 头部追踪不另造一套渲染，只把锚点换算成**相对头部的方位**再喂给既有
 * [SpatialPlacementLogic] 双耳渲染（声像+ITD+头影+距离+早期反射）。
 * 转头向右 → 声源相对方位向左转 → 声音留在原地。
 *
 * 手动定位没开 / 锚点在原点时，锚点取正前方 [FRONT_ANCHOR_Y]：
 * 声场默认在面前，校准（回正）那一刻参数恰好中性直通，转头才偏移。
 * 头追开启时整体电平锚定在锚点电平（旋转不改变距离，不该忽大忽小），
 * 前后感由低通/反射/双耳趋同随相对方位变化来表达。
 *
 * 姿态来源是手机的 game rotation vector（陀螺+加速度融合），
 * 它测的是**手机**朝向不是真头——手机与头同向转动时等价，
 * 这是无耳机 IMU 时的真实边界，界面如实标注。
 */
object HeadTrackingLogic {

    /** 手动锚点缺席时声源的默认世界位置：正前方 */
    const val FRONT_ANCHOR_Y = 0.65f

    /** 灵敏度范围：1 = 转多少声源反转多少 */
    const val MIN_SENSITIVITY = 0.5f
    const val MAX_SENSITIVITY = 1.5f

    fun clampSensitivity(value: Float): Float =
        if (value.isFinite()) value.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY) else 1f

    /** 角度归一到 (-π, π] */
    fun wrapPi(angleRad: Float): Float {
        if (!angleRad.isFinite()) return 0f
        var a = angleRad % (2f * PI.toFloat())
        if (a > PI) a -= 2f * PI.toFloat()
        if (a <= -PI) a += 2f * PI.toFloat()
        return a
    }

    /**
     * Y-up 四元数 (x,y,z,w) 的偏航角（绕 +Y，右手系）。
     * 水平转动全量提取，俯仰/翻滚不进声源方位（声场只在水平面转）。
     */
    fun yawFromYUpQuaternion(x: Float, y: Float, z: Float, w: Float): Float {
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() || !w.isFinite()) return 0f
        return wrapPi(2f * atan2(y, w))
    }

    /**
     * 传感器层上报的 yawDegrees（HeadPoseMath 约定：ENU 重映射后绕 Y，
     * 头/手机向右转时为负）→ 本文件约定「向右转为正」的弧度。
     */
    fun headYawRadFromSensorYawDegrees(sensorYawDegrees: Float): Float =
        if (sensorYawDegrees.isFinite()) {
            wrapPi(-sensorYawDegrees * PI.toFloat() / 180f)
        } else {
            0f
        }

    /** 校准偏移：回正 = 记下当前原始偏航，之后相对偏航 = 原始 − 偏移 */
    fun relativeYaw(rawYawRad: Float, calibrationOffsetRad: Float): Float =
        wrapPi(rawYawRad - calibrationOffsetRad)

    /** 世界锚点：手动位置有效就用它，否则正前方 */
    fun anchor(manualEnabled: Boolean, x: Float, y: Float): Pair<Float, Float> =
        resolveAnchor(manualEnabled, x, y).first

    /**
     * 锚点 + 是否来自手动定位。默认正前方锚点是虚拟的：它的半径只决定
     * 转头时方位变化的幅度，本身不该给声音上色（校准时必须中性直通）；
     * 手动锚点则是用户选定的真实位置，其电平要原样保留。
     */
    private fun resolveAnchor(
        manualEnabled: Boolean,
        x: Float,
        y: Float,
    ): Pair<Pair<Float, Float>, Boolean> {
        val cx = if (x.isFinite()) x.coerceIn(-1f, 1f) else 0f
        val cy = if (y.isFinite()) y.coerceIn(-1f, 1f) else 0f
        return if (manualEnabled && hypot(cx, cy) > 0.05f) {
            (cx to cy) to true
        } else {
            (0f to FRONT_ANCHOR_Y) to false
        }
    }

    /**
     * 锚点 → 相对头部的位置：方位角减去头偏航×灵敏度，半径不变。
     * 方位角约定 0 = 正前、+ = 右（atan2(x, y)）。
     */
    fun relativePlacement(
        anchorX: Float,
        anchorY: Float,
        headYawRad: Float,
        sensitivity: Float,
    ): Pair<Float, Float> {
        val radius = hypot(anchorX, anchorY).coerceAtMost(1f)
        if (radius <= 0f) return 0f to 0f
        val azimuth = atan2(anchorX, anchorY) -
            wrapPi(headYawRad) * clampSensitivity(sensitivity)
        return (radius * sin(azimuth)) to (radius * cos(azimuth))
    }

    /** 相对位置的方位角（弧度，0 正前、+ 右）；原点为 0 */
    fun azimuthRad(x: Float, y: Float): Float =
        if (x.isFinite() && y.isFinite() && hypot(x, y) > 0.001f) atan2(x, y) else 0f

    /** 一次声场链求解结果：空间处理器参数 + 个人 HRTF 用的相对方位 */
    data class SpatialChainResult(
        val params: SpatialParams,
        val azimuthRad: Float,
        val relativeX: Float,
        val relativeY: Float,
    )

    /**
     * 手动定位 × 头部追踪 × 个人 HRTF 的唯一合成点。
     *
     * [personalHrtfOwnsBinaural] = 个人 HRTF 开着时，ITD 与头影低通
     * 由它按头围模型独占（见 PersonalHrtfLogic），这里把空间参数的
     * 延时/低通剥成中性，避免两套 ITD 叠成两倍；声像、距离增益、
     * 早期反射、双耳趋同仍归空间定位。
     */
    fun solveSpatialChain(
        manualEnabled: Boolean,
        manualX: Float,
        manualY: Float,
        headTrackingEnabled: Boolean,
        headYawRad: Float,
        sensitivity: Float,
        personalHrtfOwnsBinaural: Boolean,
    ): SpatialChainResult {
        if (!manualEnabled && !headTrackingEnabled) {
            return SpatialChainResult(SpatialParams(), 0f, 0f, 0f)
        }
        val (anchorPoint, isManualAnchor) =
            resolveAnchor(manualEnabled, manualX, manualY)
        val (anchorX, anchorY) = anchorPoint
        val (relX, relY) = if (headTrackingEnabled) {
            relativePlacement(anchorX, anchorY, headYawRad, sensitivity)
        } else {
            anchorX to anchorY
        }
        var params = SpatialPlacementLogic.params(relX, relY)
        if (headTrackingEnabled) {
            // 旋转不改变距离：整体电平锚定在锚点电平，只让声像比随方位走，
            // 否则声源转到脑后会被距离增益再压一遍、转回来又涨，听感泵动。
            val anchorParams = SpatialPlacementLogic.params(anchorX, anchorY)
            // 手动锚点锚定其自身电平；默认正前方锚点锚定中性电平（双耳各 1），
            // 否则锚点半径带来的距离增益会让校准点平白响一截、不再直通。
            val anchorLevel = if (isManualAnchor) {
                anchorParams.leftGain + anchorParams.rightGain
            } else {
                2f
            }
            val relLevel = params.leftGain + params.rightGain
            if (relLevel > 0.001f) {
                val scale = (anchorLevel / relLevel).coerceIn(0.8f, 1.25f)
                params = params.copy(
                    leftGain = params.leftGain * scale,
                    rightGain = params.rightGain * scale,
                )
            }
        }
        if (personalHrtfOwnsBinaural) {
            params = params.copy(
                leftDelayMs = 0f,
                rightDelayMs = 0f,
                leftLowpass = 1f,
                rightLowpass = 1f,
            )
        }
        return SpatialChainResult(params, azimuthRad(relX, relY), relX, relY)
    }
}

/**
 * 偏航一阶低通平滑：传感器抖动不进声场，真实转头跟得上。
 * 时间常数 [tauMs]（默认 90ms：50Hz 采样下约 4–5 帧收敛大半，
 * 配合音频侧 30ms 参数平滑无拉链声）；跨 ±π 环绕走最短弧。
 */
class YawSmoother(private val tauMs: Float = 90f) {

    var currentRad: Float = 0f
        private set

    fun reset(valueRad: Float = 0f) {
        currentRad = HeadTrackingLogic.wrapPi(valueRad)
    }

    /** 喂一帧原始偏航，返回平滑后偏航；dt 非法/非有限时保持不变 */
    fun update(targetRad: Float, dtMs: Float): Float {
        if (!targetRad.isFinite() || !dtMs.isFinite() || dtMs <= 0f) return currentRad
        val dt = dtMs.coerceIn(1f, 100f)
        val alpha = 1f - exp(-dt / tauMs.coerceAtLeast(1f))
        val delta = HeadTrackingLogic.wrapPi(targetRad - currentRad)
        currentRad = HeadTrackingLogic.wrapPi(currentRad + alpha * delta)
        return currentRad
    }
}
