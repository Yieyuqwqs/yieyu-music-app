package com.yieyu.core.domain.model

import kotlin.math.abs

/**
 * 空间声场手动定位的一组渲染参数（由 [SpatialPlacementLogic] 从
 * 用户拖动的二维位置算出，音频处理器逐采样平滑套用）。
 */
data class SpatialParams(
    val leftGain: Float = 1f,
    val rightGain: Float = 1f,
    /** 双耳时间差：对侧耳延迟（毫秒），声源偏哪边哪边的对侧晚到 */
    val leftDelayMs: Float = 0f,
    val rightDelayMs: Float = 0f,
    /** 一阶低通系数 0..1（1 = 全开不滤）：头影/距离让远侧与后方变暗 */
    val leftLowpass: Float = 1f,
    val rightLowpass: Float = 1f,
    /** 早期反射量 0..1：声源越靠后/越远，房间反射占比越高 */
    val reflectionGain: Float = 0f,
    /** 双耳趋同量 0..1：声源在脑后时两耳听到的内容趋于一致 */
    val monoBlend: Float = 0f,
) {
    /** 是否与直通等价（居中原点）：处理器据此整段旁路，零音染零开销 */
    val isTransparent: Boolean
        get() = leftGain == 1f && rightGain == 1f &&
            leftDelayMs == 0f && rightDelayMs == 0f &&
            leftLowpass == 1f && rightLowpass == 1f &&
            reflectionGain == 0f && monoBlend == 0f
}

/**
 * 空间声场定位的纯数学：二维位置 → 双耳渲染参数。
 *
 * 坐标：[x] -1（正左）.. 1（正右），[y] -1（脑后远处）.. 1（正前近处），
 * 原点 (0,0) 是「原样」——参数全中性，处理器旁路。
 *
 * 实现方式如实标注：这不是 HRTF 卷积（那条链是头追空间音频，
 * 需要 Steam Audio SDK），而是双耳定位的经典近似三件套——
 * ① 声像（balance 法则，居中不衰减）定左右；
 * ② ITD 双耳时间差（最大 0.65ms，约人头宽度对应的真实量级）+
 *    头影低通（对侧耳高频被头挡住）定方位感；
 * ③ 距离增益 + 低通变暗 + 早期反射（几条延时抽头模拟房间反射）+
 *    双耳趋同定前后/远近。戴耳机时方位感明确；外放时以声像与远近为主。
 */
object SpatialPlacementLogic {

    /** ITD 上限（毫秒）：声源正侧方时双耳到达时间差的真实量级 */
    const val MAX_ITD_MS = 0.65f

    /** 头影最深时对侧耳低通系数（1 = 全开） */
    const val HEAD_SHADOW_MIN = 0.45f

    /** 脑后最远时双耳低通系数 */
    const val BEHIND_LOWPASS_MIN = 0.55f

    /** 早期反射量上限（相对直达声） */
    const val MAX_REFLECTION = 0.38f

    /** 脑后双耳趋同上限 */
    const val MAX_MONO_BLEND = 0.45f

    fun params(x: Float, y: Float): SpatialParams {
        val cx = finiteClamp(x)
        val cy = finiteClamp(y)
        if (cx == 0f && cy == 0f) return SpatialParams()

        // 声像 balance 法则：居中双耳都是 1（不衰减），偏一侧只压对侧
        val leftPan = if (cx > 0f) 1f - cx else 1f
        val rightPan = if (cx < 0f) 1f + cx else 1f

        // 距离增益：前方近处略响、脑后远处略轻（幅度克制，防爆/防忽大忽小）
        val distanceGain = 1f + 0.18f * cy

        // ITD：声源偏左 → 右耳晚到，反之亦然
        val itd = abs(cx) * MAX_ITD_MS
        val leftDelay = if (cx > 0f) itd else 0f
        val rightDelay = if (cx < 0f) itd else 0f

        // 头影：对侧耳变暗；脑后（cy<0）双耳一起变暗
        val shadow = 1f - (1f - HEAD_SHADOW_MIN) * abs(cx)
        val behind = if (cy < 0f) 1f - (1f - BEHIND_LOWPASS_MIN) * (-cy) else 1f
        val leftLowpass = (if (cx > 0f) shadow else 1f) * behind
        val rightLowpass = (if (cx < 0f) shadow else 1f) * behind

        val behindAmount = if (cy < 0f) -cy else 0f
        return SpatialParams(
            leftGain = leftPan * distanceGain,
            rightGain = rightPan * distanceGain,
            leftDelayMs = leftDelay,
            rightDelayMs = rightDelay,
            leftLowpass = leftLowpass.coerceIn(0.05f, 1f),
            rightLowpass = rightLowpass.coerceIn(0.05f, 1f),
            reflectionGain = behindAmount * MAX_REFLECTION,
            monoBlend = behindAmount * MAX_MONO_BLEND,
        )
    }

    /** 位置的人话描述（界面显示当前声源在哪） */
    fun describe(x: Float, y: Float): String {
        val cx = finiteClamp(x)
        val cy = finiteClamp(y)
        val horizontal = when {
            cx <= -0.66f -> "正左"
            cx <= -0.2f -> "左"
            cx >= 0.66f -> "正右"
            cx >= 0.2f -> "右"
            else -> ""
        }
        val depth = when {
            cy >= 0.66f -> "正前近处"
            cy >= 0.2f -> "前方"
            cy <= -0.66f -> "脑后远处"
            cy <= -0.2f -> "后方"
            else -> ""
        }
        return when {
            horizontal.isEmpty() && depth.isEmpty() -> "居中原样"
            horizontal.isEmpty() -> depth
            depth.isEmpty() -> "${horizontal}侧"
            else -> "$horizontal$depth"
        }
    }

    private fun finiteClamp(value: Float): Float =
        if (value.isFinite()) value.coerceIn(-1f, 1f) else 0f
}
