package com.yieyu.core.nativebridge

import java.util.Locale

/**
 * 假无损鉴别的一次统计结果，C 侧 [yieyu::LosslessReport] 的 Kotlin 镜像。
 *
 * 为什么单独放一个文件：两个入口都要用它——
 * 独立分析器 [NativeLosslessProbe]（离线/测试）和播放会话 [NativeAudioSession]（在线）。
 * 各写一份字段映射，迟早两边对不上。
 */
data class LosslessReport(
    /** 高频边缘（Hz）；0 = 判不出来 */
    val cutoffHz: Double,
    /** 边缘两侧的跌落深度（dB）：≥60 是硬截断，<40 更像素材本身就没高频 */
    val dropDb: Double,
    /** 0..1：= score / 100 */
    val confidence: Double,
    val verdict: Int,
    /** 0..100 置信分 */
    val score: Int,
    /** 1 = 硬截断（编码器削的），0 = 自然衰减（老录音/母带） */
    val hardEdge: Int,
    /** 已累计的 FFT 帧数 */
    val frames: Int,
    /** 已统计秒数 */
    val seconds: Double,
) {
    /** 有没有得出档位（帧数不够时是 false，界面必须如实说"还在攒"） */
    val isConclusive: Boolean get() = verdict != VERDICT_UNKNOWN

    /** 给人看的一句话；永远带"大概率"三个字 */
    val label: String
        get() = when (verdict) {
            VERDICT_TRUE -> "大概率真无损 · ${score} 分（内容到 ${fmt(cutoffHz)}）"
            VERDICT_320 -> "大概率 320k 转码 · ${score} 分（硬削在 ${fmt(cutoffHz)}）"
            VERDICT_MID -> "大概率 192~256k · ${score} 分（硬削在 ${fmt(cutoffHz)}）"
            VERDICT_LOW -> "大概率 128k 或更低 · ${score} 分（硬削在 ${fmt(cutoffHz)}）"
            VERDICT_SOFT -> "高频自然衰减到 ${fmt(cutoffHz)}，判不了真假 · ${score} 分"
            else -> "还判不了（已统计 ${"%.1f".format(Locale.US, seconds)} 秒）"
        }

    /** 一行紧凑写法，塞进音频自检行用（完整面板见 P4） */
    val short: String
        get() = if (!isConclusive) {
            "?" + "%.0fs".format(Locale.US, seconds)
        } else {
            "%.1fk/%.2f/%d".format(Locale.US, cutoffHz / 1000.0, confidence, verdict)
        }

    private fun fmt(hz: Double): String =
        if (hz >= 1000.0) "%.1fk".format(Locale.US, hz / 1000.0)
        else "%.0fHz".format(Locale.US, hz)

    companion object {
        const val VERDICT_UNKNOWN = 0
        const val VERDICT_TRUE = 1
        const val VERDICT_320 = 2
        const val VERDICT_MID = 3
        const val VERDICT_LOW = 4
        const val VERDICT_SOFT = 5

        /** JNI 一次回填的槽位数 */
        const val SLOTS = 8

        /**
         * 从 JNI 槽位还原；长度不对返回 null（不猜）。
         * 槽位值全部做有限性/范围钳制：native 回填 NaN 或超大帧数时
         * 不能让 Double→Int 溢出成负数、或把 NaN 带进界面格式化。
         * 格式化固定 Locale.US，避免逗号小数点地区把 "19,5k" 塞进自检行解析。
         */
        fun fromSlots(slots: DoubleArray): LosslessReport? {
            if (slots.size < SLOTS) return null
            return LosslessReport(
                cutoffHz = finiteNonNegative(slots[0]),
                dropDb = if (slots[1].isFinite()) slots[1] else 0.0,
                confidence = if (slots[2].isFinite()) slots[2].coerceIn(0.0, 1.0) else 0.0,
                verdict = slots[3].toIntClamped(VERDICT_UNKNOWN, VERDICT_SOFT),
                score = slots[6].toIntClamped(0, 100),
                hardEdge = slots[7].toIntClamped(0, 1),
                frames = slots[4].toIntClamped(0, Int.MAX_VALUE),
                seconds = finiteNonNegative(slots[5]),
            )
        }

        private fun finiteNonNegative(value: Double): Double =
            if (value.isFinite() && value > 0.0) value else 0.0

        /** NaN→min；超界钳到 [min, max]（含 >Int.MAX_VALUE 的帧数） */
        private fun Double.toIntClamped(min: Int, max: Int): Int = when {
            isNaN() -> min
            this <= min.toDouble() -> min
            this >= max.toDouble() -> max
            else -> toInt()
        }
    }
}
