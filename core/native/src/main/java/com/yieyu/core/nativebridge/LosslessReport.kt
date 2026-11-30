package com.yieyu.core.nativebridge

/**
 * 假无损鉴别的一次统计结果，C 侧 [yieyu::LosslessReport] 的 Kotlin 镜像。
 *
 * 为什么单独放一个文件：两个入口都要用它——
 * 独立分析器 [NativeLosslessProbe]（离线/测试）和播放会话 [NativeAudioSession]（在线）。
 * 各写一份字段映射，迟早两边对不上。
 */
data class LosslessReport(
    /** 高频截止点（Hz）；0 = 判不出来 */
    val cutoffHz: Double,
    /** 截止点以上的残余电平（dB，相对 1~4kHz）；越小说明切得越干净 */
    val levelDb: Double,
    /** 0..1：数据量与墙壁干净程度的乘积 */
    val confidence: Double,
    val verdict: Int,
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
            VERDICT_TRUE -> "大概率真无损（截止 ${fmt(cutoffHz)}）"
            VERDICT_320 -> "大概率 320k 转码（截止 ${fmt(cutoffHz)}）"
            VERDICT_MID -> "大概率 192~256k（截止 ${fmt(cutoffHz)}）"
            VERDICT_LOW -> "大概率 128k 或更低（截止 ${fmt(cutoffHz)}）"
            else -> "还判不了（已统计 ${"%.1f".format(seconds)} 秒）"
        }

    /** 一行紧凑写法，塞进音频自检行用（完整面板见 P4） */
    val short: String
        get() = if (!isConclusive) {
            "?" + "%.0fs".format(seconds)
        } else {
            "%.1fk/%.2f/%d".format(cutoffHz / 1000.0, confidence, verdict)
        }

    private fun fmt(hz: Double): String =
        if (hz >= 1000.0) "%.1fk".format(hz / 1000.0) else "%.0fHz".format(hz)

    companion object {
        const val VERDICT_UNKNOWN = 0
        const val VERDICT_TRUE = 1
        const val VERDICT_320 = 2
        const val VERDICT_MID = 3
        const val VERDICT_LOW = 4

        /** JNI 一次回填的槽位数 */
        const val SLOTS = 6

        /** 从 JNI 的 6 个槽位还原；长度不对返回 null（不猜） */
        fun fromSlots(slots: DoubleArray): LosslessReport? {
            if (slots.size < SLOTS) return null
            return LosslessReport(
                cutoffHz = slots[0],
                levelDb = slots[1],
                confidence = slots[2],
                verdict = slots[3].toInt(),
                frames = slots[4].toInt(),
                seconds = slots[5],
            )
        }
    }
}
