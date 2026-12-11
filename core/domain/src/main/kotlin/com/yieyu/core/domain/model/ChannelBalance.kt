package com.yieyu.core.domain.model

import kotlin.math.roundToInt

/**
 * 左右平衡 / 单耳混音的纯逻辑（播放链处理器在 core:player）。
 *
 * 平衡 [balance]：-1 = 全左，0 = 居中，+1 = 全右。
 * 增益律是「只衰减对侧、不放大本侧」：居中时双声道恒 1.0 逐样本原样，
 * 往右推只把左声道线性压到 0，右声道不动——不会因为推平衡把信号
 * 顶进削波，也不会居中时整体掉 3dB（等功率律的代价）。
 *
 * 单耳混音 [MonoMode]：先做平衡，再把双声道下混 (L+R)/2 送到目标耳，
 * 另一侧恒静音。先平衡后下混的顺序意味着：平衡推满左 + 单耳右耳，
 * 右耳听到的是左声道内容——两个控件叠加语义可预测，不互相吞掉。
 * 下混而不是只取一侧：只取左声道会丢掉右声道里的乐器（同 DualEarLogic）。
 */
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
        if (balance.isFinite()) balance.coerceIn(-1f, 1f) else 0f

    /** 左声道增益 0..1：平衡往右（正）时衰减左 */
    fun leftGain(balance: Float): Float {
        val b = clampBalance(balance)
        return if (b > 0f) 1f - b else 1f
    }

    /** 右声道增益 0..1：平衡往左（负）时衰减右 */
    fun rightGain(balance: Float): Float {
        val b = clampBalance(balance)
        return if (b < 0f) 1f + b else 1f
    }

    /** 中性（居中 + 单耳关）：处理器走逐字节直通快路 */
    fun isNeutral(balance: Float, mono: MonoMode): Boolean =
        clampBalance(balance) == 0f && mono == MonoMode.OFF

    /**
     * PCM16 一帧处理：平衡 → 单耳下混，输出恒立体声 [left, right]。
     * 单声道源在处理器层先复制成双声道再进这里（平衡/单耳才有意义）。
     */
    fun processFrame(
        left: Short,
        right: Short,
        balance: Float,
        mono: MonoMode,
    ): IntArray {
        val l = scale(left, leftGain(balance))
        val r = scale(right, rightGain(balance))
        if (mono == MonoMode.OFF) return intArrayOf(l, r)
        val mixed = ((l + r) / 2).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        return when (mono) {
            MonoMode.LEFT -> intArrayOf(mixed, 0)
            MonoMode.RIGHT -> intArrayOf(0, mixed)
            MonoMode.BOTH -> intArrayOf(mixed, mixed)
            MonoMode.OFF -> intArrayOf(l, r)
        }
    }

    private fun scale(sample: Short, gain: Float): Int =
        if (gain == 1f) {
            sample.toInt()
        } else {
            (sample * gain).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        }
}
