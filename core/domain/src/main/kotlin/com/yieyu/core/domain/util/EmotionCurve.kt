package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.LyricLine
import kotlin.math.abs

/**
 * 歌词情绪曲线的输入构建（纯逻辑，可单测）：把整首歌切成等时段，
 * 每段算 valence（效价 -1..1）/ arousal（唤醒 0..1）/ energy
 * （音频能量 0..1，-1 未知），交给 C++ 内核融合平滑找高潮
 * （dsp/emotion_curve.h）。这里只负责「歌词说了什么」，融合口径
 * 不在这里重复实现。
 *
 * 词典口径（如实标注：这是关键词启发式，不是语义理解）：
 * - 中英双语情绪词表，每词带效价与唤醒权重；段内命中取加权平均，
 *   否定词（不/没/never 等）紧邻时效价翻转一半；
 * - 无命中段效价向 0 收、唤醒取基线，再由歌词密度（字/秒）与
 *   感叹/重复标点抬唤醒——副歌通常唱得密、喊得响，这条是真信号；
 * - energy 来自波形峰值桶（播放时实测），没播到的段为 -1 未知，
 *   内核只用唤醒度并报覆盖率，界面如实标注，不编能量。
 */
object EmotionCurve {

    /** 默认分段数：约每段 8-12 秒（4 分钟歌），曲线够细又不抖 */
    const val DEFAULT_SEGMENTS = 24

    data class SegmentInput(
        val startMs: Long,
        val endMs: Long,
        val valence: Float,
        val arousal: Float,
        /** 音频能量 0..1；-1 = 还没播到/无波形，未知 */
        val energy: Float,
        /** 段内代表歌词行（高潮标注用）；无歌词段为 null */
        val lyricSample: String?,
        /** 段内命中的情绪词数（0 = 纯基线，界面可据此降置信） */
        val keywordHits: Int,
    )

    data class Inputs(
        val segments: List<SegmentInput>,
        /** 有歌词行的段占比 */
        val lyricCoverage: Float,
    ) {
        val valence: FloatArray get() = FloatArray(segments.size) { segments[it].valence }
        val arousal: FloatArray get() = FloatArray(segments.size) { segments[it].arousal }
        val energy: FloatArray get() = FloatArray(segments.size) { segments[it].energy }
    }

    /**
     * 构建分段输入。[waveformPeaks] 每桶 0..1、-1 未知（WaveformState
     * 口径），空数组 = 无波形。时长未知/歌词为空时仍按时长分段，
     * 效价全中性——界面应先看 lyricCoverage 再决定画不画。
     */
    fun buildInputs(
        lines: List<LyricLine>,
        durationMs: Long,
        waveformPeaks: FloatArray,
        segmentCount: Int = DEFAULT_SEGMENTS,
    ): Inputs {
        val count = segmentCount.coerceIn(4, 64)
        val duration = durationMs.coerceAtLeast(1L)
        val segmentMs = duration / count
        val sorted = lines.filter { it.text.isNotBlank() }.sortedBy { it.timeMs }
        var lyricSegments = 0
        val segments = (0 until count).map { index ->
            val start = index * segmentMs
            val end = if (index == count - 1) duration else (index + 1) * segmentMs
            val inSegment = sorted.filter { it.timeMs in start until end }
            if (inSegment.isNotEmpty()) lyricSegments++
            val score = scoreLines(inSegment, (end - start) / 1000f)
            SegmentInput(
                startMs = start,
                endMs = end,
                valence = score.valence,
                arousal = score.arousal,
                energy = energyOf(waveformPeaks, index, count),
                lyricSample = inSegment.maxByOrNull { abs(scoreOf(it.text).valence) }
                    ?.text?.trim()?.take(24)
                    ?: inSegment.firstOrNull()?.text?.trim()?.take(24),
                keywordHits = score.hits,
            )
        }
        return Inputs(segments, lyricSegments.toFloat() / count)
    }

    private fun energyOf(peaks: FloatArray, segment: Int, segmentCount: Int): Float {
        if (peaks.isEmpty()) return -1f
        val from = segment * peaks.size / segmentCount
        val to = ((segment + 1) * peaks.size / segmentCount).coerceAtLeast(from + 1)
        var sum = 0f
        var known = 0
        for (i in from until minOf(to, peaks.size)) {
            if (peaks[i] >= 0f) {
                sum += peaks[i].coerceIn(0f, 1f)
                known++
            }
        }
        if (known == 0) return -1f
        // 峰值桶均值偏高，压到能量量级（与 SongAudioFeatures.energy 同口径约）
        return (sum / known * 0.85f).coerceIn(0f, 1f)
    }

    internal data class LineScore(val valence: Float, val arousal: Float, val hits: Int)

    private fun scoreLines(lines: List<LyricLine>, seconds: Float): LineScore {
        if (lines.isEmpty()) return LineScore(0f, BASE_AROUSAL * 0.7f, 0)
        var valenceSum = 0f
        var arousalSum = 0f
        var hits = 0
        var chars = 0
        var exclaims = 0
        for (line in lines) {
            val score = scoreOf(line.text)
            valenceSum += score.valence * score.hits
            arousalSum += score.arousal * score.hits
            hits += score.hits
            chars += line.text.count { !it.isWhitespace() }
            exclaims += line.text.count { it == '!' || it == '！' }
        }
        val density = if (seconds > 0f) chars / seconds else 0f
        // 歌词密度唤醒：2 字/秒抒情慢歌基线，8 字/秒以上副歌快唱拉满
        val densityArousal = ((density - 2f) / 6f).coerceIn(0f, 1f) * 0.45f
        val exclaimArousal = (exclaims * 0.06f).coerceAtMost(0.18f)
        val keywordArousal = if (hits > 0) arousalSum / hits else BASE_AROUSAL
        val arousal = (keywordArousal * 0.65f + densityArousal + exclaimArousal +
            BASE_AROUSAL * 0.2f).coerceIn(0f, 1f)
        val valence = if (hits > 0) {
            (valenceSum / hits).coerceIn(-1f, 1f)
        } else {
            0f
        }
        return LineScore(valence, arousal, hits)
    }

    /** 单行词典打分：valence 为命中词效价均值（无命中 0），arousal 同理 */
    internal fun scoreOf(text: String): LineScore {
        val lower = text.lowercase()
        var valenceSum = 0f
        var arousalSum = 0f
        var hits = 0
        for ((word, weight) in LEXICON) {
            var index = lower.indexOf(word)
            while (index >= 0) {
                val negated = NEGATIONS.any { neg ->
                    index >= neg.length &&
                        lower.substring(index - neg.length, index) == neg
                }
                valenceSum += if (negated) -weight.valence * 0.5f else weight.valence
                arousalSum += weight.arousal
                hits++
                index = lower.indexOf(word, index + word.length)
            }
        }
        if (hits == 0) return LineScore(0f, BASE_AROUSAL, 0)
        return LineScore(valenceSum / hits, arousalSum / hits, hits)
    }

    private const val BASE_AROUSAL = 0.35f

    private data class Weight(val valence: Float, val arousal: Float)

    private val NEGATIONS = listOf("不", "没", "别", "无", "not ", "never ", "no ")

    /**
     * 情绪词表：效价 -1（极低沉）..1（极明亮），唤醒 0..1。
     * 只收指向明确的词，宁缺毋滥——中性词进表只会把曲线拉平。
     */
    private val LEXICON: List<Pair<String, Weight>> = listOf(
        // 明亮 / 高唤醒
        "快乐" to Weight(0.9f, 0.8f), "开心" to Weight(0.9f, 0.75f),
        "幸福" to Weight(0.9f, 0.6f), "自由" to Weight(0.8f, 0.7f),
        "飞翔" to Weight(0.8f, 0.75f), "阳光" to Weight(0.8f, 0.55f),
        "梦想" to Weight(0.7f, 0.65f), "希望" to Weight(0.7f, 0.55f),
        "勇敢" to Weight(0.7f, 0.75f), "燃烧" to Weight(0.5f, 0.95f),
        "狂欢" to Weight(0.8f, 0.95f), "跳舞" to Weight(0.8f, 0.9f),
        "热烈" to Weight(0.7f, 0.9f), "绽放" to Weight(0.8f, 0.7f),
        "闪耀" to Weight(0.8f, 0.7f), "胜利" to Weight(0.9f, 0.85f),
        "微笑" to Weight(0.8f, 0.45f), "笑容" to Weight(0.8f, 0.45f),
        "甜蜜" to Weight(0.85f, 0.5f), "心动" to Weight(0.7f, 0.8f),
        "爱你" to Weight(0.85f, 0.65f), "相爱" to Weight(0.85f, 0.6f),
        "拥抱" to Weight(0.7f, 0.5f), "温暖" to Weight(0.75f, 0.4f),
        "美好" to Weight(0.8f, 0.45f), "青春" to Weight(0.65f, 0.7f),
        "出发" to Weight(0.6f, 0.7f), "远方" to Weight(0.5f, 0.55f),
        "happy" to Weight(0.9f, 0.8f), "love" to Weight(0.8f, 0.65f),
        "dance" to Weight(0.8f, 0.9f), "fire" to Weight(0.5f, 0.95f),
        "alive" to Weight(0.8f, 0.85f), "free" to Weight(0.8f, 0.7f),
        "shine" to Weight(0.8f, 0.7f), "dream" to Weight(0.65f, 0.6f),
        "party" to Weight(0.8f, 0.95f), "beautiful" to Weight(0.8f, 0.5f),
        "forever" to Weight(0.6f, 0.55f), "heart" to Weight(0.5f, 0.65f),
        // 低沉 / 低唤醒
        "悲伤" to Weight(-0.9f, 0.4f), "难过" to Weight(-0.85f, 0.4f),
        "眼泪" to Weight(-0.85f, 0.5f), "哭泣" to Weight(-0.9f, 0.55f),
        "孤独" to Weight(-0.8f, 0.35f), "寂寞" to Weight(-0.8f, 0.35f),
        "离别" to Weight(-0.8f, 0.45f), "告别" to Weight(-0.75f, 0.45f),
        "思念" to Weight(-0.5f, 0.45f), "想念" to Weight(-0.45f, 0.45f),
        "遗憾" to Weight(-0.75f, 0.4f), "后悔" to Weight(-0.8f, 0.45f),
        "失望" to Weight(-0.8f, 0.4f), "绝望" to Weight(-0.95f, 0.6f),
        "黑暗" to Weight(-0.8f, 0.5f), "雨天" to Weight(-0.55f, 0.3f),
        "下雨" to Weight(-0.5f, 0.3f), "寒冷" to Weight(-0.6f, 0.3f),
        "心碎" to Weight(-0.95f, 0.6f), "伤痛" to Weight(-0.9f, 0.55f),
        "痛苦" to Weight(-0.9f, 0.6f), "疲惫" to Weight(-0.6f, 0.25f),
        "迷茫" to Weight(-0.65f, 0.35f), "失去" to Weight(-0.8f, 0.45f),
        "离开" to Weight(-0.7f, 0.45f), "分手" to Weight(-0.85f, 0.55f),
        "再见" to Weight(-0.6f, 0.4f), "空虚" to Weight(-0.75f, 0.3f),
        "沉默" to Weight(-0.45f, 0.2f), "安静" to Weight(-0.1f, 0.15f),
        "sad" to Weight(-0.85f, 0.4f), "cry" to Weight(-0.85f, 0.55f),
        "tears" to Weight(-0.85f, 0.5f), "lonely" to Weight(-0.8f, 0.35f),
        "goodbye" to Weight(-0.75f, 0.45f), "broken" to Weight(-0.85f, 0.55f),
        "pain" to Weight(-0.9f, 0.6f), "dark" to Weight(-0.75f, 0.5f),
        "rain" to Weight(-0.5f, 0.3f), "gone" to Weight(-0.7f, 0.45f),
        "miss you" to Weight(-0.5f, 0.45f), "hurt" to Weight(-0.85f, 0.55f),
        // 高唤醒 / 紧张（效价中性偏负）
        "疯狂" to Weight(0.2f, 0.95f), "呐喊" to Weight(0.1f, 0.95f),
        "尖叫" to Weight(-0.2f, 0.95f), "愤怒" to Weight(-0.7f, 0.9f),
        "恐惧" to Weight(-0.85f, 0.85f), "害怕" to Weight(-0.8f, 0.8f),
        "心跳" to Weight(0.3f, 0.85f), "奔跑" to Weight(0.5f, 0.9f),
        "crazy" to Weight(0.2f, 0.95f), "scream" to Weight(-0.1f, 0.95f),
        "afraid" to Weight(-0.8f, 0.8f), "run" to Weight(0.4f, 0.85f),
    )
}
