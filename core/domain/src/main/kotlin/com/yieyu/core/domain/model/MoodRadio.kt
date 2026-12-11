package com.yieyu.core.domain.model

import java.util.ArrayDeque
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * 情绪电台：用本地分析出的 BPM / 调性 / 能量给资料库里的歌粗分情绪，
 * 按用户选的心情组一台「电台」（一串歌）。
 *
 * 诚实边界（不编造）：
 * - 只用**真的分析过且置信过线**的歌（[SongAudioFeatures.usableForMood]，
 *   或 BPM 置信过线时退而用 BPM+能量）；没分析过的歌一首都不硬塞，
 *   结果里如实回报「已分析 X / 共 Y 首」；
 * - 情绪判定是能量×大小调×速度的粗分，不是读心。文案只说「偏轻快」
 *   「偏安静」，不替用户断言他现在什么心情（情绪边界：温柔、不冒犯、
 *   低落向只陪伴不调侃）。
 *
 * 纯逻辑放 domain：打分与组单边界必须能单测，不能靠真机手感。
 */
enum class Mood(
    val label: String,
    /** 电台页一句温柔的副标题；不预设用户心情，只描述这台歌的走向 */
    val tagline: String,
) {
    ENERGETIC("轻快出发", "节奏明快，适合把步子迈开一点"),
    BRIGHT("明亮晴天", "大调偏多，像窗帘拉开了一半"),
    CALM("安静放空", "慢下来也没关系，歌会陪你坐一会儿"),
    NIGHT_COMPANION("夜里陪伴", "偏小调、偏安静，不催你振作，就陪着"),
}

/** 电台里的一首歌 + 为什么入选（界面如实展示依据，不装玄学） */
data class MoodTrack(
    val song: Song,
    val features: SongAudioFeatures,
    /** 0..1，越高越贴合所选情绪 */
    val score: Float,
    /** 如「128 BPM · C 大调 · 能量偏高」 */
    val reason: String,
)

/**
 * 一次组单结果。[tracks] 为空不等于出错：看 [analyzedCount]——
 * 0 是「还没分析数据」的如实降级，界面应引导先听歌攒分析，
 * 而不是拿没分析的歌冒充电台。
 */
data class MoodRadioResult(
    val mood: Mood,
    val tracks: List<MoodTrack>,
    /** 资料库里有可用分析数据的歌数 */
    val analyzedCount: Int,
    /** 参与评估的歌总数（资料库并集） */
    val poolCount: Int,
) {
    val hasAnalysis: Boolean get() = analyzedCount > 0
}

object MoodRadio {

    const val DEFAULT_LIMIT = 30

    /** 特征表键：与播放器 TempoKeyCache 同形（平台枚举名|id） */
    fun featureKey(song: Song): String = "${song.source.name}|${song.id}"

    /**
     * 这首歌的分析数据够不够格参与情绪组单。
     * 调性路线（能量+大小调）或 BPM 路线（速度+能量）任一过线即可；
     * 两条都不过线 = 数据太薄，不拿来做决策（只配在歌曲信息里展示）。
     */
    fun isUsable(features: SongAudioFeatures): Boolean =
        features.usableForMood ||
            (features.usableForPace &&
                features.analyzedSeconds >= SongAudioFeatures.MOOD_MIN_SECONDS)

    /**
     * 给一首已分析的歌按情绪打分 0..1。三个维度加权：
     * 能量（最主要）、速度（BPM 归一）、大小调（小调偏内收）。
     * 缺哪个维度就只用剩下的重新归一权重——缺数据不等于 0 分，
     * 也不假装有那个维度。
     */
    fun score(mood: Mood, features: SongAudioFeatures): Float {
        // 目标点：(能量, 速度归一 0..1, 小调倾向 0=大调 1=小调)
        val (targetEnergy, targetTempo, targetMinor) = when (mood) {
            Mood.ENERGETIC -> Triple(0.85f, 0.8f, 0.25f)
            Mood.BRIGHT -> Triple(0.6f, 0.55f, 0f)
            Mood.CALM -> Triple(0.2f, 0.25f, 0.4f)
            Mood.NIGHT_COMPANION -> Triple(0.3f, 0.3f, 1f)
        }
        var weighted = 0f
        var weights = 0f
        // 能量恒有测值（RMS 估计），但分析太短时不可信，isUsable 已挡
        weighted += closeness(features.energy, targetEnergy) * WEIGHT_ENERGY
        weights += WEIGHT_ENERGY
        if (features.hasBpm && features.bpmConfidence >= SongAudioFeatures.PACE_MIN_CONFIDENCE) {
            weighted += closeness(tempoNorm(features.bpm!!), targetTempo) * WEIGHT_TEMPO
            weights += WEIGHT_TEMPO
        }
        if (features.hasKey && features.keyConfidence >= SongAudioFeatures.MOOD_MIN_CONFIDENCE) {
            val minor = if (features.keyMinor) 1f else 0f
            weighted += closeness(minor, targetMinor) * WEIGHT_MODE
            weights += WEIGHT_MODE
        }
        return if (weights > 0f) (weighted / weights).coerceIn(0f, 1f) else 0f
    }

    /**
     * 组一台电台：从 [pool] 里挑有可用分析的歌，按贴合度排序，
     * 再做一遍「同歌手不连排」的轻重排（电台感），截到 [limit]。
     * [random] 只用于同分段的轻微打散（换一批），可注入以便单测。
     */
    fun build(
        mood: Mood,
        pool: List<Song>,
        featuresByKey: Map<String, SongAudioFeatures>,
        limit: Int = DEFAULT_LIMIT,
        random: Random = Random.Default,
    ): MoodRadioResult {
        val usable = pool.mapNotNull { song ->
            val features = featuresByKey[featureKey(song)] ?: return@mapNotNull null
            if (!isUsable(features)) return@mapNotNull null
            MoodTrack(song, features, score(mood, features), reasonOf(features))
        }
        // 先按分数分档（0.05 一档），档内洗牌：换一批有变化，
        // 但不会把明显不贴合的歌洗到最前面冒充贴合
        val ranked = usable
            .groupBy { (it.score / SCORE_BAND).toInt() }
            .entries.sortedByDescending { it.key }
            .flatMap { (_, band) -> band.shuffled(random) }
        return MoodRadioResult(
            mood = mood,
            tracks = spreadArtists(ranked).take(limit.coerceAtLeast(0)),
            analyzedCount = usable.size,
            poolCount = pool.size,
        )
    }

    /** 入选依据一行：有什么说什么，没有的维度不写 */
    fun reasonOf(features: SongAudioFeatures): String {
        val parts = mutableListOf<String>()
        if (features.hasBpm) parts += "${features.bpm!!.roundToInt()} BPM"
        if (features.hasKey) {
            parts += "${SongAudioFeatures.KEY_NAMES[features.keyPc!!]} " +
                if (features.keyMinor) "小调" else "大调"
        }
        parts += when {
            features.energy >= 0.66f -> "能量偏高"
            features.energy >= 0.36f -> "能量适中"
            else -> "能量偏低"
        }
        return parts.joinToString(" · ")
    }

    /** BPM 归一：60 以下算慢、160 以上算快，中间线性 */
    internal fun tempoNorm(bpm: Float): Float =
        ((bpm - 60f) / 100f).coerceIn(0f, 1f)

    private fun closeness(value: Float, target: Float): Float =
        (1f - abs(value.coerceIn(0f, 1f) - target)).coerceIn(0f, 1f)

    /**
     * 同歌手不连排：每步优先取「剩余曲目最多」的歌手（同量时取原排名
     * 最靠前者），上一首的歌手暂避一位。这是重排字符串的经典解法：
     * 只要最大歌手占比不超过一半就保证零连排；占比过半时连排不可避免，
     * 也能压到最少且不丢歌。旧实现「挑最靠前的不同歌手」会被自己
     * 逼进死角（如 B A A A C 会排成 B A C A A，明明可以零连排）。
     * O(n log 歌手数)，只在打开电台页时算一次，不在逐帧路径上。
     */
    internal fun spreadArtists(tracks: List<MoodTrack>): List<MoodTrack> {
        if (tracks.size <= 1) return tracks
        // 按歌手分组，组内保持原排名顺序；下标用于同量时按排名取舍
        val queues = LinkedHashMap<String, ArrayDeque<Pair<Int, MoodTrack>>>()
        tracks.forEachIndexed { index, track ->
            queues.getOrPut(track.song.artist) { ArrayDeque() }.addLast(index to track)
        }
        // 堆元素：歌手 to (剩余数, 组内最早下标)；剩余数大者优先，同量下标小者优先
        val heap = PriorityQueue<Pair<String, Pair<Int, Int>>>(
            compareByDescending<Pair<String, Pair<Int, Int>>> { it.second.first }
                .thenBy { it.second.second },
        )
        queues.forEach { (artist, queue) ->
            heap.add(artist to (queue.size to queue.first().first))
        }
        val out = ArrayList<MoodTrack>(tracks.size)
        var lastArtist: String? = null
        while (heap.isNotEmpty()) {
            val top = heap.poll()
            val chosen = if (top.first != lastArtist || heap.isEmpty()) {
                top
            } else {
                // 剩余最多的是上一首歌手：先取次多的，把它放回堆里等下一位
                val second = heap.poll()
                heap.add(top)
                second
            }
            val queue = queues.getValue(chosen.first)
            out += queue.removeFirst().second
            lastArtist = chosen.first
            if (queue.isNotEmpty()) {
                heap.add(chosen.first to (queue.size to queue.first().first))
            }
        }
        return out
    }

    private const val WEIGHT_ENERGY = 0.5f
    private const val WEIGHT_TEMPO = 0.3f
    private const val WEIGHT_MODE = 0.2f
    private const val SCORE_BAND = 0.05f
}
