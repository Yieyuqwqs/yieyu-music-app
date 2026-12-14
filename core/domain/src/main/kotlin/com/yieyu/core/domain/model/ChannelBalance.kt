package com.yieyu.core.domain.model

import com.yieyu.core.domain.util.finiteCoerceIn

import kotlin.math.roundToInt

/** 左右平衡 / 单耳混音的纯逻辑（播放链处理器在 core:player）。平衡 [balance]：-1 = 全左，
 * 0 = 居中，+1 = 全右。 */
enum class MonoMode(val label: String) {
    OFF("关"),
    LEFT("只左耳"),
    RIGHT("只右耳"),
    BOTH("双耳单声道"),
    ;

    companion object {
        fun fromOrdinal(ordinal: Int): MonoMode =
            entries.getOrElse(ordinal) { OFF }
    }
}

object ChannelBalanceLogic {

    /** 平衡钳制：非有限回居中，绝不把 NaN 乘进样本 */
    fun clampBalance(balance: Float): Float =
        balance.finiteCoerceIn(-1f, 1f, 0f)

    /** 左声道增益 0..1：平衡往右（正）时衰减左 */
    fun leftGain(balance: Float): Float =
        1f - clampBalance(balance).coerceAtLeast(0f)

    /** 右声道增益 0..1：平衡往左（负）时衰减右 */
    fun rightGain(balance: Float): Float =
        1f + clampBalance(balance).coerceAtMost(0f)

    /** 中性（居中 + 单耳关）：处理器走逐字节直通快路 */
    fun isNeutral(balance: Float, mono: MonoMode): Boolean =
        clampBalance(balance) == 0f && mono == MonoMode.OFF

    /** PCM16 一帧处理：平衡 → 单耳下混，输出恒立体声 [left, right]。单声道源在处理器层先复制
     * 成双声道再进这里（平衡/单耳才有意义）。 */
    fun processFrame(
        left: Short,
        right: Short,
        balance: Float,
        mono: MonoMode,
    ): IntArray {
        val l = scale(left, leftGain(balance))
        val r = scale(right, rightGain(balance))
        val mixed = ((l + r) / 2).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        return when (mono) {
            MonoMode.LEFT -> intArrayOf(mixed, 0)
            MonoMode.RIGHT -> intArrayOf(0, mixed)
            MonoMode.BOTH -> intArrayOf(mixed, mixed)
            MonoMode.OFF -> intArrayOf(l, r)
        }
    }

    // gain == 1 时乘法恒等、钳制无-op，与直通逐字一致，不必分叉
    private fun scale(sample: Short, gain: Float): Int =
        (sample * gain).roundToInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
}
