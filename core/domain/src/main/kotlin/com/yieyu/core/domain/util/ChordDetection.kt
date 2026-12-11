package com.yieyu.core.domain.util

import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 和弦估计（纯逻辑）：输入 C++ 内核短时色度（12 维，0=C..11=B，
 * 半衰期约 0.35s，见 tempo_key.h 的 short chroma），与和弦模板做
 * 余弦相似度匹配。估计在 Kotlin 侧而不是内核里，是为了可单测、
 * 模板可调，且 2Hz 调用成本可忽略（96 个候选 × 12 维）。
 *
 * 诚实语义：色度能量太低（静音/前奏未起）、最佳匹配太弱、或与
 * 次优拉不开间隔时返回未知，界面如实显示「未识别」，不编和弦。
 * 这是基于色度的粗估计：转位、挂留、复杂延伸音可能判成近亲和弦，
 * 置信度会如实偏低。
 */
object ChordDetection {

    enum class Quality(val suffix: String, val label: String) {
        MAJOR("", "大三"),
        MINOR("m", "小三"),
        DIMINISHED("dim", "减三"),
        AUGMENTED("aug", "增三"),
        DOMINANT7("7", "属七"),
        MAJOR7("maj7", "大七"),
        MINOR7("m7", "小七"),
        SUS4("sus4", "挂四"),
    }

    data class Chord(
        /** 根音音级 0=C..11=B */
        val rootPc: Int,
        val quality: Quality,
        /** 置信度 0..1（匹配度 + 与次优间隔） */
        val confidence: Float,
    ) {
        /** 如「C」「Am」「G7」「Fmaj7」 */
        val label: String
            get() = "${ROOT_NAMES[rootPc]}${quality.suffix}"

        /** 如「C 大三 · 置信 72%」 */
        val summary: String
            get() = "$label ${quality.label} · 置信 ${(confidence * 100).roundToInt()}%"
    }

    val ROOT_NAMES = listOf(
        "C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B",
    )

    /** 模板：相对根音的音程与权重（根音最重，三音定大小调次之） */
    private val TEMPLATES: Map<Quality, List<Pair<Int, Float>>> = mapOf(
        Quality.MAJOR to listOf(0 to 1.0f, 4 to 0.85f, 7 to 0.9f),
        Quality.MINOR to listOf(0 to 1.0f, 3 to 0.85f, 7 to 0.9f),
        Quality.DIMINISHED to listOf(0 to 1.0f, 3 to 0.85f, 6 to 0.9f),
        Quality.AUGMENTED to listOf(0 to 1.0f, 4 to 0.85f, 8 to 0.9f),
        Quality.DOMINANT7 to listOf(0 to 1.0f, 4 to 0.8f, 7 to 0.85f, 10 to 0.75f),
        Quality.MAJOR7 to listOf(0 to 1.0f, 4 to 0.8f, 7 to 0.85f, 11 to 0.75f),
        Quality.MINOR7 to listOf(0 to 1.0f, 3 to 0.8f, 7 to 0.85f, 10 to 0.75f),
        Quality.SUS4 to listOf(0 to 1.0f, 5 to 0.85f, 7 to 0.9f),
    )

    /** 色度总能量下限：低于此视为没在出声/太弱，不判 */
    const val MIN_CHROMA_ENERGY = 0.02f

    /** 最佳余弦相似度下限：低于此判不了 */
    const val MIN_SIMILARITY = 0.62f

    /**
     * 从 12 维色度估计和弦。[chroma] 任意非负尺度（内部归一）；
     * 长度不足 12 / 含 NaN / 能量太低返回 null（未知）。
     */
    fun estimate(chroma: FloatArray): Chord? {
        if (chroma.size < 12) return null
        var energy = 0f
        var normSq = 0f
        for (i in 0 until 12) {
            val v = chroma[i]
            if (!v.isFinite() || v < 0f) return null
            energy += v
            normSq += v * v
        }
        if (energy < MIN_CHROMA_ENERGY || normSq <= 0f) return null
        val norm = sqrt(normSq)

        var best: Chord? = null
        var bestSim = -1f
        var secondSim = -1f
        for (root in 0 until 12) {
            for ((quality, notes) in TEMPLATES) {
                var dot = 0f
                var templateNormSq = 0f
                for ((interval, weight) in notes) {
                    dot += chroma[(root + interval) % 12] * weight
                    templateNormSq += weight * weight
                }
                val sim = dot / (norm * sqrt(templateNormSq))
                if (sim > bestSim) {
                    secondSim = bestSim
                    bestSim = sim
                    best = Chord(root, quality, 0f)
                } else if (sim > secondSim) {
                    secondSim = sim
                }
            }
        }
        val winner = best ?: return null
        if (bestSim < MIN_SIMILARITY) return null
        // 置信：匹配度本身 + 与次优的间隔（近亲和弦贴身时如实降）
        val margin = (bestSim - secondSim).coerceAtLeast(0f)
        val confidence = (
            ((bestSim - MIN_SIMILARITY) / (1f - MIN_SIMILARITY)).coerceIn(0f, 1f) * 0.65f +
                (margin / 0.12f).coerceIn(0f, 1f) * 0.35f
            ).coerceIn(0f, 1f)
        if (confidence < 0.12f) return null
        return winner.copy(confidence = confidence)
    }
}

/**
 * 和弦显示平滑：新和弦要连续出现 [confirmations] 次才切换显示，
 * 避免逐帧抖动在两个近亲和弦之间跳；未知（null）连续出现
 * [unknownConfirmations] 次才清掉显示（乐句间隙不闪断）。
 * 调用方按固定节拍（如 2Hz）喂估计结果。
 */
class ChordTracker(
    private val confirmations: Int = 2,
    private val unknownConfirmations: Int = 3,
) {
    var current: ChordDetection.Chord? = null
        private set

    private var pending: ChordDetection.Chord? = null
    private var pendingCount = 0
    private var unknownCount = 0

    /** 喂一次估计，返回当前应显示的和弦（null = 未识别） */
    fun update(estimate: ChordDetection.Chord?): ChordDetection.Chord? {
        if (estimate == null) {
            pending = null
            pendingCount = 0
            unknownCount++
            if (unknownCount >= unknownConfirmations) current = null
            return current
        }
        unknownCount = 0
        val shown = current
        if (shown != null &&
            shown.rootPc == estimate.rootPc &&
            shown.quality == estimate.quality
        ) {
            // 同和弦只刷新置信度，不等确认
            current = estimate
            pending = null
            pendingCount = 0
            return current
        }
        if (pending?.rootPc == estimate.rootPc &&
            pending?.quality == estimate.quality
        ) {
            pendingCount++
        } else {
            pending = estimate
            pendingCount = 1
        }
        if (pendingCount >= confirmations || shown == null) {
            current = estimate
            pending = null
            pendingCount = 0
        }
        return current
    }

    fun reset() {
        current = null
        pending = null
        pendingCount = 0
        unknownCount = 0
    }
}
