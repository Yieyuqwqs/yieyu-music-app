package com.yieyu.core.domain.util

import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 听力保护 + 听力测试个人 EQ 的纯逻辑（可单测）。
 *
 * 口径如实：手机没有校准过的声压级，这里的一切 dB 都是相对满幅
 * （dBFS）/相对值，不是临床听力图、更不是医疗诊断。个人 EQ 的
 * 作用是「哪个频段要开更大声才听见，就给那个频段多补一点」，
 * 用半增益规则（补阈值差的一半）避免过补刺耳。
 */
object HearingCare {

    /** 输出上限可调范围（相对满幅 dB，0 = 不封顶的满幅） */
    const val CAP_MIN_DB = -24f
    const val CAP_MAX_DB = 0f
    const val CAP_DEFAULT_DB = -6f

    fun dbToGain(db: Float): Float =
        if (db.isFinite()) 10f.pow(db / 20f) else 1f

    fun gainToDb(gain: Float): Float =
        if (gain.isFinite() && gain > 0f) 20f * kotlin.math.log10(gain) else 0f

    /**
     * 听力保护封顶：总增益（主增益 × 响度增益）不得超过上限。
     * 只压不抬：用户增益低于上限时原样通过。关时原样返回。
     * 这是增益链的唯一下发点调用的纯函数，重启/切歌都绕不过。
     */
    fun cappedTotalGain(totalGain: Float, capEnabled: Boolean, capDb: Float): Float {
        if (!totalGain.isFinite()) return 1f
        if (!capEnabled) return totalGain
        val cap = dbToGain(capDb.coerceIn(CAP_MIN_DB, CAP_MAX_DB))
        return minOf(totalGain, cap)
    }

    /** 系统媒体音量占比的提醒线：超过此值界面提醒（非强制，系统音量归用户） */
    const val SYSTEM_VOLUME_WARN_RATIO = 0.85f

    // ------------------------------------------------------------ 听力测试

    /** 测试频率（Hz）：覆盖人声与音乐主要频段，低到高 */
    val TEST_FREQUENCIES_HZ = listOf(250, 500, 1000, 2000, 4000, 8000)

    /** 纯音起始电平 dBFS（很小声，逐步加大，绝不一上来就大声） */
    const val TONE_START_DB = -55f

    /** 纯音电平硬上限 dBFS：测试音永不超过此值，防误操作伤耳 */
    const val TONE_MAX_DB = -12f

    const val TONE_STEP_DB = 5f

    /** 纯音播放增益（电平先钳到安全范围再换算） */
    fun toneGain(levelDb: Float): Float =
        dbToGain(levelDb.coerceIn(-70f, TONE_MAX_DB))

    /**
     * 纯音包络：首尾各 [fadeFraction] 淡入淡出（余弦），中间平坦。
     * 没有包络的纯音开关瞬间有咔哒声，还会让用户误判「听到了」。
     */
    fun toneEnvelope(position01: Float, fadeFraction: Float = 0.15f): Float {
        val p = position01.coerceIn(0f, 1f)
        val fade = fadeFraction.coerceIn(0.01f, 0.5f)
        return when {
            p < fade -> 0.5f - 0.5f * kotlin.math.cos(
                (Math.PI * p / fade).toFloat(),
            )
            p > 1f - fade -> 0.5f - 0.5f * kotlin.math.cos(
                (Math.PI * (1f - p) / fade).toFloat(),
            )
            else -> 1f
        }
    }

    /**
     * 一次听力测试的状态机（上升法）：每个频率从小声开始，
     * 用户说「没听到」就 +5dB 再放，说「听到了」记下该电平为
     * 阈值、进下一频率。放到硬上限还没听到，记为上限并标记
     * [Threshold.atLimit]（真实阈值可能更高，如实标注）。
     */
    class HearingTestSession(
        val frequenciesHz: List<Int> = TEST_FREQUENCIES_HZ,
    ) {
        data class Threshold(
            val frequencyHz: Int,
            /** 刚好听见的电平 dBFS（越高 = 该频段越不敏感） */
            val levelDb: Float,
            /** true = 到安全上限仍未听见，阈值只是下限 */
            val atLimit: Boolean,
        )

        private val results = mutableListOf<Threshold>()
        private var index = 0

        var currentLevelDb: Float = TONE_START_DB
            private set

        val currentFrequencyHz: Int?
            get() = frequenciesHz.getOrNull(index)

        val isFinished: Boolean get() = index >= frequenciesHz.size

        /** 已测/总频率数（进度展示） */
        val progress: Pair<Int, Int> get() = results.size to frequenciesHz.size

        val thresholds: List<Threshold> get() = results.toList()

        /**
         * 回答当前纯音。返回 true = 状态已推进（换电平/换频率/结束），
         * 测试已结束时返回 false。
         */
        fun answer(heard: Boolean): Boolean {
            val freq = currentFrequencyHz ?: return false
            if (heard) {
                results += Threshold(freq, currentLevelDb, atLimit = false)
                advance()
            } else if (currentLevelDb >= TONE_MAX_DB) {
                results += Threshold(freq, TONE_MAX_DB, atLimit = true)
                advance()
            } else {
                currentLevelDb = minOf(currentLevelDb + TONE_STEP_DB, TONE_MAX_DB)
            }
            return true
        }

        private fun advance() {
            index++
            currentLevelDb = TONE_START_DB
        }
    }

    // ------------------------------------------------------------ 个人 EQ

    /** 31 段 EQ 中心频率（与 feature/player 的 EQ_BAND_HZ 同表） */
    val EQ_BAND_HZ = intArrayOf(
        20, 25, 31, 40, 50, 63, 80, 100, 125, 160,
        200, 250, 315, 400, 500, 630, 800, 1000, 1250, 1600,
        2000, 2500, 3150, 4000, 5000, 6300, 8000, 10000, 12500, 16000, 20000,
    )

    /** 个人 EQ 单段最大补偿 dB（再高就刺耳/削波，不给） */
    const val PERSONAL_EQ_MAX_BOOST_DB = 12f

    /**
     * 阈值 → 31 段个人 EQ 增益（dB，恒 31 个）。
     *
     * 规则：以最敏感频率的阈值为基准，各频段补偿 = 阈值差 × 0.5
     * （半增益规则），钳 0..+12dB；测试频点之间按 log 频率线性
     * 插值，测试范围外（<250 / >8000）保持边缘值渐入到 0 的一半，
     * 不给没测过的极低/极高频乱加增益。阈值全平 → 全 0（平坦，
     * 如实，不硬凑曲线）。最后整体下移一部分，让曲线
     * 有升有降、总电平不暴涨（防削波）。
     */
    fun personalEqGainsDb(
        thresholds: List<HearingTestSession.Threshold>,
    ): FloatArray {
        val gains = FloatArray(EQ_BAND_HZ.size)
        if (thresholds.size < 2) return gains
        val sorted = thresholds.sortedBy { it.frequencyHz }
        val best = sorted.minOf { it.levelDb }
        // 每个测试频点的补偿量
        val points = sorted.map { t ->
            val boost = ((t.levelDb - best) * 0.5f)
                .coerceIn(0f, PERSONAL_EQ_MAX_BOOST_DB)
            t.frequencyHz.toFloat() to boost
        }
        if (points.all { it.second <= 0f }) return gains
        for (band in EQ_BAND_HZ.indices) {
            val hz = EQ_BAND_HZ[band].toFloat()
            gains[band] = when {
                hz <= points.first().first -> {
                    // 250Hz 以下没测：向低频渐衰到边缘值的一半
                    val ratio = (log2(hz / points.first().first) / 3f)
                        .coerceIn(-1f, 0f)
                    points.first().second * (1f + ratio * 0.5f)
                }
                hz >= points.last().first -> {
                    val ratio = (log2(hz / points.last().first) / 2f)
                        .coerceIn(0f, 1f)
                    points.last().second * (1f - ratio * 0.5f)
                }
                else -> {
                    var value = 0f
                    for (i in 0 until points.lastIndex) {
                        val (f1, g1) = points[i]
                        val (f2, g2) = points[i + 1]
                        if (hz in f1..f2) {
                            val t = log2(hz / f1) / log2(f2 / f1)
                            value = g1 + (g2 - g1) * t
                            break
                        }
                    }
                    value
                }
            }
        }
        // 整体下移最大增益的 35%：曲线相对形状不变，总电平不暴涨，
        // 也不把没补偿的频段压得太薄
        val maxGain = gains.max()
        val shift = maxGain * 0.35f
        for (band in gains.indices) {
            gains[band] = (gains[band] - shift)
                .coerceIn(-PERSONAL_EQ_MAX_BOOST_DB, PERSONAL_EQ_MAX_BOOST_DB)
        }
        return gains
    }

    /** 阈值结果一行摘要，如「250Hz -40dB · 8kHz -20dB（上限未听见）」 */
    fun thresholdsSummary(
        thresholds: List<HearingTestSession.Threshold>,
    ): String = thresholds.joinToString(" · ") { t ->
        val freq = if (t.frequencyHz >= 1000) {
            "${t.frequencyHz / 1000}kHz"
        } else {
            "${t.frequencyHz}Hz"
        }
        "$freq ${t.levelDb.roundToInt()}dB" +
            if (t.atLimit) "（上限未听见）" else ""
    }

    /** 两组阈值的最大差（dB）：差太小说明听力均衡，EQ 接近平坦 */
    fun thresholdSpreadDb(
        thresholds: List<HearingTestSession.Threshold>,
    ): Float {
        if (thresholds.size < 2) return 0f
        return abs(
            thresholds.maxOf { it.levelDb } - thresholds.minOf { it.levelDb },
        )
    }
}
