package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.Song
import kotlin.math.abs

/**
 * 跨平台同曲匹配（纯函数，无网络）：判断两个平台的条目是不是**同一首歌的同一版本**。
 *
 * 原则：宁可不换源，也不能换错歌。判定分三档：
 * - [MatchConfidence.HIGH]：歌名核心一致 + 歌手有交集 + 版本标记一致 +
 *   时长接近（±3s 或 1.5%）——自动换源直接用；
 * - [MatchConfidence.MEDIUM]：歌名/歌手对得上，但有一项没法校验或略有出入
 *   （缺时长、歌手未知、版本后缀单边存在、时长差稍大）——手动换源列表里
 *   明示后由用户选；其中只有「仅缺时长」一种允许自动换源（番茄分享导入
 *   的曲目没有时长，不放行就永远播不了，标注里会如实说明未校验时长）；
 * - 不匹配（返回 null）：歌名核心不同、同名但歌手无交集（同名异曲）、
 *   Live/Remix/伴奏等版本标记单边存在、时长差过大。
 *
 * 版本后缀谨慎处理：Remaster/重制版视为同一录音（忽略）；Live、Remix、
 * DJ、伴奏、翻唱、不插电、加速/减速等是**不同录音**，单边出现即不匹配；
 * 「深情版/烟嗓版」这类自由后缀单边出现只降到 MEDIUM（可能是同一录音
 * 换了个标题，也可能不是，交给用户在手动列表里判断）。
 */
enum class MatchConfidence(val label: String) {
    HIGH("高置信"),
    MEDIUM("中置信"),
}

/** MEDIUM 的降级原因；自动换源策略按它区分，不靠文案猜 */
enum class MatchDowngrade(val label: String) {
    /** 一方缺时长，没法用时长校验（其余都对得上） */
    MISSING_DURATION("未校验时长"),

    /** 时长差在 3–6s（或 1.5%–3%）：可能同曲不同剪辑 */
    DURATION_GAP("时长略有出入"),

    /** 一方歌手未知/群星，没法用歌手校验 */
    UNKNOWN_ARTIST("歌手未校验"),

    /** 版本后缀（如「深情版」）只在一边出现 */
    VERSION_QUALIFIER("版本后缀不一致"),
}

/** 一次匹配的结论；[downgrades] 为空即 HIGH */
data class MatchAssessment(
    val confidence: MatchConfidence,
    val downgrades: List<MatchDowngrade> = emptyList(),
    /** 两边都有时长时的差值 ms；缺时长为 null */
    val durationDiffMs: Long? = null,
) {
    /**
     * 能否在播放失败时**自动**换到这个候选：
     * HIGH 可以；MEDIUM 只放行「仅缺时长」（歌名+歌手+版本全对，
     * 只是没时长可校验）。其余 MEDIUM 必须用户手动选。
     */
    val autoAcceptable: Boolean
        get() = confidence == MatchConfidence.HIGH ||
            downgrades == listOf(MatchDowngrade.MISSING_DURATION)

    /** 给用户看的置信说明，如「高置信 · 时长差 1s」「中置信 · 未校验时长」 */
    val label: String
        get() = buildString {
            append(confidence.label)
            downgrades.forEach { append(" · ").append(it.label) }
            durationDiffMs?.let { append(" · 时长差 ").append(it / 1000).append('s') }
        }
}

/** 手动换源列表 / 自动换源共用的候选条目 */
data class CrossSourceCandidate(
    val song: Song,
    val assessment: MatchAssessment,
)

object SongMatcher {

    /** 时长强容差：±3s 或 1.5%，取大者 */
    private const val STRONG_DIFF_MS = 3_000L
    private const val STRONG_RATIO = 0.015

    /** 时长弱容差：±6s 或 3%，取大者；超出即判不同曲 */
    private const val WEAK_DIFF_MS = 6_000L
    private const val WEAK_RATIO = 0.03

    /**
     * 判断 [candidate] 是否与 [target] 同曲；不同曲返回 null。
     * 同平台同 id 不是「换源候选」，也返回 null（调用方按平台过滤，
     * 这里再兜一层，免得手动列表里出现自己）。
     */
    fun assess(target: Song, candidate: Song): MatchAssessment? {
        if (target.source == candidate.source && target.id == candidate.id) return null

        val targetTitle = parseTitle(target.title)
        val candidateTitle = parseTitle(candidate.title)
        if (targetTitle.core.isEmpty() || targetTitle.core != candidateTitle.core) return null

        // 不同录音的版本标记单边出现 → 不是同一版本，直接否决
        if (targetTitle.recordingTags != candidateTitle.recordingTags) return null

        val downgrades = mutableListOf<MatchDowngrade>()
        if (targetTitle.qualifiers != candidateTitle.qualifiers) {
            downgrades += MatchDowngrade.VERSION_QUALIFIER
        }

        // 歌手：两边都已知且无交集 = 同名异曲，否决；一方未知只降级
        val targetArtists = parseArtists(target.artist) + targetTitle.featured
        val candidateArtists = parseArtists(candidate.artist) + candidateTitle.featured
        when {
            targetArtists.isEmpty() || candidateArtists.isEmpty() ->
                downgrades += MatchDowngrade.UNKNOWN_ARTIST
            targetArtists.intersect(candidateArtists).isEmpty() -> return null
        }

        var durationDiffMs: Long? = null
        if (target.durationMs > 0 && candidate.durationMs > 0) {
            val diff = abs(target.durationMs - candidate.durationMs)
            durationDiffMs = diff
            val base = maxOf(target.durationMs, candidate.durationMs).toDouble()
            when {
                diff <= maxOf(STRONG_DIFF_MS, (base * STRONG_RATIO).toLong()) -> Unit
                diff <= maxOf(WEAK_DIFF_MS, (base * WEAK_RATIO).toLong()) ->
                    downgrades += MatchDowngrade.DURATION_GAP
                else -> return null
            }
        } else {
            downgrades += MatchDowngrade.MISSING_DURATION
        }

        return MatchAssessment(
            confidence = if (downgrades.isEmpty()) {
                MatchConfidence.HIGH
            } else {
                MatchConfidence.MEDIUM
            },
            downgrades = downgrades,
            durationDiffMs = durationDiffMs,
        )
    }

    /**
     * 从一批搜索结果里挑同曲候选并排序：HIGH 在前，
     * 同档按时长差小者优先；同平台同 id 去重（保留先出现的一份）。
     * 排序是稳定的：调用方先按平台优先序排好的输入，同档保持平台序。
     */
    fun rank(target: Song, candidates: List<Song>): List<CrossSourceCandidate> =
        candidates
            .distinctBy { "${it.source.name}|${it.id}" }
            .mapNotNull { song -> assess(target, song)?.let { CrossSourceCandidate(song, it) } }
            .sortedWith(
                compareBy<CrossSourceCandidate> { it.assessment.confidence.ordinal }
                    .thenBy { it.assessment.downgrades.size }
                    .thenBy { it.assessment.durationDiffMs ?: Long.MAX_VALUE },
            )

    // ---------------------------------------------------------------- 归一化

    private data class ParsedTitle(
        /** 去掉版本/feat 后缀并归一化的歌名核心 */
        val core: String,
        /** 不同录音的版本标记（live/remix/伴奏…），两边必须相等 */
        val recordingTags: Set<String>,
        /** 自由版本后缀（深情版/烟嗓版…），不一致只降级 */
        val qualifiers: Set<String>,
        /** 标题里 feat. / 原唱 的歌手（归一化名） */
        val featured: Set<String>,
    )

    /** 不同录音的版本词 → 标记名。命中即从核心里摘掉并记标记 */
    private val RECORDING_TAGS: List<Pair<String, List<String>>> = listOf(
        "live" to listOf("live", "现场", "演唱会", "音乐会版"),
        "remix" to listOf("remix", "混音版", "重混"),
        "dj" to listOf("dj版", "dj remix", "慢摇", "串烧"),
        "instrumental" to listOf("instrumental", "伴奏", "纯音乐", "karaoke", "卡拉ok"),
        "acoustic" to listOf("acoustic", "不插电", "木吉他版"),
        "cover" to listOf("cover", "翻唱"),
        "demo" to listOf("demo", "小样"),
        "sped" to listOf("sped up", "加速版", "倍速版"),
        "slowed" to listOf("slowed", "减速版", "慢速版"),
        "nightcore" to listOf("nightcore"),
        "8d" to listOf("8d"),
    )

    /** 同一录音的后缀词：直接摘掉，不记标记（Remaster 与原版是同一录音） */
    private val IGNORED_SUFFIXES = listOf(
        "remaster", "remastered", "重制版", "重置版", "高清版", "无损版",
        "完整版", "原版", "official", "mv", "音频", "audio",
    )

    private val BRACKET_REGEX = Regex("""[（(\[【]([^）)\]】]*)[）)\]】]""")
    private val FEAT_REGEX = Regex(
        """(?i)\b(?:feat\.?|ft\.?|featuring)\s+(.+)$""",
    )

    private fun parseTitle(raw: String): ParsedTitle {
        var text = raw.trim()
        val featured = mutableSetOf<String>()

        // 括号段逐个分类：版本标记 / 自由后缀 / feat / 原唱 / 忽略词
        val tags = mutableSetOf<String>()
        val qualifiers = mutableSetOf<String>()
        text = BRACKET_REGEX.replace(text) { match ->
            val inner = match.groupValues[1].trim()
            val lower = inner.lowercase()
            val feat = FEAT_REGEX.find(inner)
            when {
                feat != null -> {
                    featured += parseArtists(feat.groupValues[1])
                    ""
                }
                // 「原唱 张惠妹」这类括号是歌手信息不是版本，歌手进交集校验
                // （番茄分享标题常见：《你好毒（原唱 张学友）》—世纪金曲）
                lower.startsWith("原唱") -> {
                    featured += parseArtists(inner.removePrefix("原唱").trim())
                    ""
                }
                else -> {
                    val tag = recordingTagOf(lower)
                    when {
                        tag != null -> {
                            tags += tag
                            ""
                        }
                        IGNORED_SUFFIXES.any { lower.contains(it) } -> ""
                        inner.isBlank() -> ""
                        // 剩下的括号内容（如「深情版」「粤语」）当自由后缀：
                        // 不进核心，但两边不一致要降级，不能假装没看见
                        else -> {
                            qualifiers += normalize(inner)
                            ""
                        }
                    }
                }
            }
        }

        // 括号外的尾巴：裸 feat. 与「歌名 - Live」形态的裸版本段
        FEAT_REGEX.find(text)?.let { feat ->
            featured += parseArtists(feat.groupValues[1])
            text = text.substring(0, feat.range.first)
        }
        if (text.contains('-')) {
            val tail = text.substringAfterLast('-').trim().lowercase()
            val tailTag = recordingTagOf(tail)
            if (tailTag != null) {
                tags += tailTag
                text = text.substringBeforeLast('-').trim()
            }
        }

        return ParsedTitle(
            core = normalize(text),
            recordingTags = tags,
            qualifiers = qualifiers,
            featured = featured,
        )
    }

    private fun recordingTagOf(lowerText: String): String? =
        RECORDING_TAGS.firstOrNull { (_, words) -> words.any { lowerText.contains(it) } }?.first

    /** 歌手串 → 归一化名集合；未知/群星视为「不知道」返回空集 */
    internal fun parseArtists(raw: String): Set<String> {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return emptySet()
        return cleaned
            .split('/', '、', '&', ',', '，', ';', '；', '+')
            .map { part ->
                // 「甲 feat. 乙」在歌手栏里也常见，拆开分别算
                part.split(Regex("""(?i)\b(?:feat\.?|ft\.?|featuring)\b"""))
            }
            .flatten()
            .map { normalize(it) }
            .filter { it.isNotEmpty() && it !in UNKNOWN_ARTISTS }
            .toSet()
    }

    private val UNKNOWN_ARTISTS = setOf(
        "未知歌手", "未知", "群星", "variousartists", "various", "佚名", "网络歌手",
    )

    /**
     * 文本归一化：全角转半角、转小写、去掉空白与标点。
     * 只做等价变换，不做繁简/同音等猜测——猜错就是换错歌。
     */
    internal fun normalize(raw: String): String {
        val builder = StringBuilder(raw.length)
        for (ch in raw) {
            val half = when (ch) {
                in '！'..'～' -> (ch.code - 0xFEE0).toChar()
                '　' -> ' '
                else -> ch
            }
            if (half.isLetterOrDigit()) builder.append(half.lowercaseChar())
        }
        return builder.toString()
    }
}
