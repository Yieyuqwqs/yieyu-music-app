package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.Song
import kotlin.math.abs

/** 跨平台同曲匹配（纯函数，无网络）：判断两个平台的条目是不是同一首歌的同一版本。原则：宁可不换源，
 * 也不能换错歌。 */
enum class MatchConfidence(val label: String) {
    HIGH("高置信"),
    MEDIUM("中置信"),
}

/** MEDIUM 的降级原因；自动换源策略按它区分，不靠文案猜 */
enum class MatchDowngrade(val label: String) {
    /** 一方缺时长，没法用时长校验（其余都对得上） */
    MISSING_DURATION("未校验时长"),

    /** 时长差超出 HIGH 上限但在弱容差内：可能同曲不同剪辑 */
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
    /** 能否在播放失败时自动换到这个候选：HIGH 可以；MEDIUM 只放行「仅缺时长」（歌名+歌手+版本全对，
     * 只是没时长可校验）。其余 MEDIUM 必须用户手动选。 */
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

    /** 时长强容差（HIGH 上限）：min(max(3s, 1.5%), 5s)。长歌按 1.5% 放宽到 9s+
     * 会把不同剪辑误判同曲，5s 封顶收紧。 */
    private const val STRONG_DIFF_MS = 3_000L
    private const val STRONG_RATIO = 0.015
    private const val STRONG_DIFF_CAP_MS = 5_000L

    /** 时长弱容差：±6s 或 3%，取大者；超出即判不同曲 */
    private const val WEAK_DIFF_MS = 6_000L
    private const val WEAK_RATIO = 0.03

    /** 判断 [candidate] 是否与 [target] 同曲；不同曲返回 null。同平台同 id 不是「换源候选」，
     * 也返回 null（调用方按平台过滤，这里再兜一层，免得手动列表里出现自己）。 */
    fun assess(target: Song, candidate: Song): MatchAssessment? {
        val targetTitle = parseTitle(target.title)
        val candidateTitle = parseTitle(candidate.title)
        // 否决表：同平台同 id / 核心名对不上 / 不同录音版本标记单边出现
        val vetoed = listOf(
            target.source == candidate.source && target.id == candidate.id,
            targetTitle.core.isEmpty() || targetTitle.core != candidateTitle.core,
            targetTitle.recordingTags != candidateTitle.recordingTags,
        ).any { it }
        if (vetoed) return null

        // 歌手：两边都已知且无交集 = 同名异曲，否决；一方未知只降级
        val targetArtists = parseArtists(target.artist) + targetTitle.featured
        val candidateArtists = parseArtists(candidate.artist) + candidateTitle.featured
        val artistUnknown = targetArtists.isEmpty() || candidateArtists.isEmpty()
        val artistVeto = !artistUnknown &&
            targetArtists.intersect(candidateArtists).isEmpty()

        val durationDiffMs = listOf(target.durationMs, candidate.durationMs)
            .takeIf { durations -> durations.all { it > 0 } }
            ?.let { abs(target.durationMs - candidate.durationMs) }
        // 比例基数是目标曲时长：用较长一方会让候选越长容差越大，
        // 边界表（240s 的 1.5%=3.6s）随候选时长漂移
        val base = target.durationMs.toDouble()
        val strongLimit = minOf(STRONG_DIFF_CAP_MS, maxOf(STRONG_DIFF_MS, (base * STRONG_RATIO).toLong()))
        val weakLimit = maxOf(WEAK_DIFF_MS, (base * WEAK_RATIO).toLong())
        val durationVeto = durationDiffMs?.let { it > weakLimit } ?: false
        if (artistVeto || durationVeto) return null

        val downgrades = listOfNotNull(
            MatchDowngrade.VERSION_QUALIFIER
                .takeIf { targetTitle.qualifiers != candidateTitle.qualifiers },
            MatchDowngrade.UNKNOWN_ARTIST.takeIf { artistUnknown },
            MatchDowngrade.DURATION_GAP
                .takeIf { durationDiffMs?.let { it > strongLimit } ?: false },
            MatchDowngrade.MISSING_DURATION.takeIf { durationDiffMs == null },
        )
        return MatchAssessment(
            // 降级数 0 -> HIGH，>=1 -> MEDIUM
            confidence = listOf(MatchConfidence.HIGH, MatchConfidence.MEDIUM)[
                downgrades.size.coerceAtMost(1)
            ],
            downgrades = downgrades,
            durationDiffMs = durationDiffMs,
        )
    }

    /** 从一批搜索结果里挑同曲候选并排序：HIGH 在前，同档按时长差小者优先；
     * 同平台同 id 去重（保留先出现的一份）。排序是稳定的：调用方先按平台优先序排好的输入，同档保持平台序。 */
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


    private fun parseTitle(raw: String): ParsedTitle {
        var text = raw.trim()
        val featured = mutableSetOf<String>()

        // 括号段逐个分类：版本标记 / 自由后缀 / feat / 原唱 / 忽略词
        val tags = mutableSetOf<String>()
        val qualifiers = mutableSetOf<String>()
        text = replaceBracketSegments(text) { innerRaw ->
            val inner = innerRaw.trim()
            val lower = inner.lowercase()
            val feat = featTail(inner)
            when {
                feat != null -> {
                    featured += parseArtists(feat.second)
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
        featTail(text)?.let { feat ->
            featured += parseArtists(feat.second)
            text = text.substring(0, feat.first)
        }
        text.takeIf { '-' in it }
            ?.let { recordingTagOf(it.substringAfterLast('-').trim().lowercase()) }
            ?.let { tailTag ->
                tags += tailTag
                text = text.substringBeforeLast('-').trim()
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
        // 空串 split 后归一化过滤自然落空集
        return raw.trim()
            .split('/', '、', '&', ',', '，', ';', '；', '+')
            .map { part ->
                // 「甲 feat. 乙」在歌手栏里也常见，拆开分别算
                splitOnFeatWord(part)
            }
            .flatten()
            .map { normalize(it) }
            .filter { it.isNotEmpty() && it !in UNKNOWN_ARTISTS }
            .toSet()
    }

    /**
     * 括号段逐个替换：开括号（（/[/【任一，内文不含任一闭括号，闭括号任一
     * （不要求配对，与原口径一致）。无闭括号的开括号原样保留。
     */
    private fun replaceBracketSegments(
        text: String,
        replacement: (String) -> String,
    ): String = TextScan.splice(text) { index ->
        val close = TextScan.runEnd(text, index + 1) { it !in "）)】]" }
        val valid = text[index] in "（(【[" && close in (index + 1)..<text.length
        // replacement 有副作用（记版本标记/feat 歌手），只在真命中时调用
        valid.takeIf { it }?.let { close + 1 to replacement(text.substring(index + 1, close)) }
    }

    /**
     * feat 尾巴：词边界处的 feat/ft/featuring（可带点）+ 空白 + 余下整段到行尾，
     * 返回 (feat 起始下标, 歌手段)。余下段不跨行、且必须抵达文末（文末可带
     * 一个行终止符），与原 `$` 口径一致。
     */
    private fun featTail(text: String): Pair<Int, String>? {
        val contentEnd = when {
            text.endsWith("\r\n") -> text.length - 2
            text.isNotEmpty() && TextScan.isLineTerminator(text.last()) -> text.length - 1
            else -> text.length
        }
        return (0 until contentEnd).firstNotNullOfOrNull { index ->
            featWordEnds(text, index)
                .takeIf { TextScan.isBoundary(text, index) }
                ?.firstNotNullOfOrNull { wordEnd ->
                    val artistStart = TextScan.skipSpaces(text, wordEnd)
                    val reachesEnd = artistStart > wordEnd &&
                        artistStart < contentEnd &&
                        (artistStart until contentEnd).none {
                            TextScan.isLineTerminator(text[it])
                        }
                    (index to text.substring(minOf(artistStart, contentEnd), contentEnd))
                        .takeIf { reachesEnd }
                }
        }
    }

    /**
     * 在 [start] 处按原交替顺序试 feat/ft/featuring（大小写不敏感，可带尾点），
     * 返回各候选词尾下标。featuring 会先被 feat 截成候选、失败后才轮到整词，
     * 与原交替回退同序；带点候选排在不带点之前（点是贪婪可选）。
     */
    private fun featWordEnds(text: String, start: Int): List<Int> =
        listOf("feat", "ft", "featuring")
            .filter { TextScan.startsWithIgnoreCase(text, start, it) }
            .flatMap { word ->
                val afterWord = start + word.length
                listOfNotNull(
                    (afterWord + 1).takeIf {
                        afterWord < text.length && text[afterWord] == '.'
                    },
                    afterWord,
                )
            }

    /**
     * 按 feat 词切分歌手串：词前须是词边界、词后（不含尾点时）须是词边界。
     * 带点时点后是空白不构成边界，原口径回退为只切词本身、点留给后段
     * （归一化会去掉），这里同口径：切点只在词尾不带点且其后为边界时成立，
     * 或词尾带点且点后为词字符时连点一起切。
     */
    private fun splitOnFeatWord(part: String): List<String> {
        val cuts = TextScan.collect(part) { index ->
            featCutEnd(part, index).takeIf {
                it > index && TextScan.isBoundary(part, index)
            }?.let { it to it }
        }
        val bounds = listOf(0) + cuts.flatMap { listOf(it.first, it.second) } +
            listOf(part.length)
        return bounds.chunked(2).map { (from, to) -> part.substring(from, to) }
    }

    /** feat 词在 [start] 处可作切点的结束下标（见 [splitOnFeatWord]），不可切返回 -1 */
    private fun featCutEnd(text: String, start: Int): Int =
        featWordEnds(text, start).firstOrNull { TextScan.isBoundary(text, it) } ?: -1

    private val UNKNOWN_ARTISTS = setOf(
        "未知歌手", "未知", "群星", "variousartists", "various", "佚名", "网络歌手",
    )

    /** 文本归一化：全角转半角、转小写、去掉空白与标点。只做等价变换，不做繁简/同音等猜测——猜错就是换错歌。 */
    internal fun normalize(raw: String): String = raw
        .map { ch ->
            when (ch) {
                in '！'..'～' -> (ch.code - 0xFEE0).toChar()
                '　' -> ' '
                else -> ch
            }
        }
        .filter { it.isLetterOrDigit() }
        .joinToString("") { it.lowercaseChar().toString() }
}
