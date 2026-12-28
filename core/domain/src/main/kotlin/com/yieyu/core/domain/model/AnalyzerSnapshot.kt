package com.yieyu.core.domain.model

/** 相位/电平分析快照（会话立体声抽头，内核 dsp/analyzer.h）。频谱柱走既有 spectrum 流；
 * 这里补相关系数/声像/中侧比/李萨如。 */
data class AnalyzerSnapshot(
    val peakLDb: Float,
    val peakRDb: Float,
    val rmsLDb: Float,
    val rmsRDb: Float,
    /** 相关系数 -1..1（负=折叠单声道会抵消） */
    val correlation: Float,
    /** 声像平衡 -1..1（负偏左） */
    val balance: Float,
    /** 中/侧比 dB（正=中置为主） */
    val midSideDb: Float,
    val crestDb: Float,
    /** 窗内有可测信号 */
    val valid: Boolean,
    /** 李萨如点 (x=侧, y=中) 交错数组，长度 2*points */
    val goniometer: FloatArray,
    val points: Int,
) {
    companion object {
        const val STATS_COUNT = 9
        const val MAX_POINTS = 256

        /** stats 布局与 C 侧 yieyu_session_analyze_stereo 约定一致 */
        fun fromNative(stats: FloatArray, gonio: FloatArray, points: Int): AnalyzerSnapshot? =
            stats.takeIf { it.size >= STATS_COUNT && points > 0 }?.let {
                AnalyzerSnapshot(
                    peakLDb = stats[0],
                    peakRDb = stats[1],
                    rmsLDb = stats[2],
                    rmsRDb = stats[3],
                    correlation = stats[4],
                    balance = stats[5],
                    midSideDb = stats[6],
                    crestDb = stats[7],
                    valid = stats[8] != 0f,
                    goniometer = gonio,
                    points = points.coerceAtMost(gonio.size / 2),
                )
            }
    }
}
