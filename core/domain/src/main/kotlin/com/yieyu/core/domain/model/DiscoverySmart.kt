package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.util.SongMatcher
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * C 线「发现与歌单智能」的纯逻辑：歌词搜歌的片段校验、BPM 配速组单、
 * 时间胶囊、失效替换、智能续播打分。全部不联网、不碰 Android，
 * 网络/落盘/播放由 app 层接线，判定标准只有这一份且可单测。
 *
 * 共同诚实边界：没有真实数据就不出结果——没分析过的歌不进配速单、
 * 歌词没校验过就标未校验、续播没有依据就不续，绝不拿随机/热门冒充智能。
 */

// ---------------------------------------------------------------------------
// 歌词搜歌：片段归一与命中判定
// ---------------------------------------------------------------------------

object LyricFragment {

    /** 片段最短有效字符数：太短（「我爱你」）全网都是，搜出来也分不清 */
    const val MIN_LENGTH = 4
    const val MAX_LENGTH = 60

    /**
     * 归一化：只保留字母数字并转小写（与 SongMatcher 同口径）。
     * 歌词里的标点/空格/换行不该让同一句对不上；繁简不互转（猜错就是错歌）。
     */
    fun normalize(raw: String): String = SongMatcher.normalize(raw)

    /** 用户输入是否够格搜：归一后长度在 [MIN_LENGTH]..[MAX_LENGTH] */
    fun isSearchable(raw: String): Boolean =
        normalize(raw).length in MIN_LENGTH..MAX_LENGTH

    /**
     * 在一份歌词里找含片段的行，返回命中的原文行（给界面展示依据）；
     * 找不到返回 null。逐行比对而不是整篇拼接：跨行拼出来的「命中」
     * 不是任何一句真歌词，不能拿来冒充。
     */
    fun matchedLine(fragment: String, lyric: Lyric): String? {
        val needle = normalize(fragment)
        needle.takeIf { it.length >= MIN_LENGTH } ?: return null
        return lyric.lines.firstOrNull { line ->
            normalize(line.text).contains(needle) ||
                (line.translation?.let { normalize(it).contains(needle) } == true)
        }?.text?.trim()?.takeIf { it.isNotEmpty() }
    }
}

/** 一条歌词搜歌结果：歌曲 + 校验结论。未校验与已校验严格区分展示。 */
data class LyricSearchHit(
    val song: Song,
    /** 命中的歌词原文行；null = 没校验过（平台无歌词接口/取词失败），不冒充命中 */
    val matchedLine: String?,
) {
    val verified: Boolean get() = matchedLine != null
    val sourceLabel: String get() = song.source.label
}

// ---------------------------------------------------------------------------
// BPM 配速歌单
// ---------------------------------------------------------------------------

/** 配速单里的一首 + 入选依据（步频差/半拍匹配如实写） */
data class PaceTrack(
    val song: Song,
    val bpm: Float,
    /** 与目标步频的差（半拍匹配时按 bpm×2 算） */
    val cadenceDiff: Float,
    /** true = 歌曲 BPM 约为步频一半，踩两步一拍 */
    val halfTempo: Boolean,
) {
    val reason: String
        get() = buildString {
            append(bpm.roundToInt()).append(" BPM")
            halfTempo.takeIf { it }?.let {
                append(" · 半拍匹配（×2 = ")
                    .append((bpm * 2).roundToInt()).append("）")
            }
            append(" · 与目标差 ").append(cadenceDiff.roundToInt()).append(" 步/分")
        }
}

data class PacePlaylistResult(
    val targetCadence: Int,
    val tolerance: Int,
    val tracks: List<PaceTrack>,
    /** 资料库里 BPM 分析置信过线的歌数 */
    val analyzedCount: Int,
    /** 参与评估的歌总数；覆盖率 = analyzed/pool，界面如实展示 */
    val poolCount: Int,
) {
    val coveragePercent: Int
        get() = poolCount.takeIf { it != 0 }
            ?.let { analyzedCount * 100 / it } ?: 0
}

object PacePlaylist {

    const val MIN_CADENCE = 100
    const val MAX_CADENCE = 210
    const val DEFAULT_TOLERANCE = 6

    /**
     * 按目标步频组单：只用 BPM 置信过线（[SongAudioFeatures.usableForPace]）
     * 的歌；全拍（bpm≈步频）与半拍（bpm×2≈步频）都算匹配并标注，
     * 按步频差升序（最贴合的在前，跑起来不用挑）。
     */
    fun build(
        targetCadence: Int,
        tolerance: Int = DEFAULT_TOLERANCE,
        pool: List<Song>,
        featuresByKey: Map<String, SongAudioFeatures>,
        limit: Int = 50,
    ): PacePlaylistResult {
        val target = targetCadence.coerceIn(MIN_CADENCE, MAX_CADENCE)
        val tol = tolerance.coerceIn(1, 20)
        // 置信过线的歌（analyzed 口径含 BPM 为空者，与原实现一致）
        val analyzedSongs = pool.mapNotNull { song ->
            featuresByKey[MoodRadio.featureKey(song)]
                ?.takeIf { it.usableForPace }
                ?.let { song to it }
        }
        val tracks = analyzedSongs.mapNotNull { (song, features) ->
            features.bpm?.let { bpm ->
                // 全拍与半拍取差更小者，半拍如实标注
                val fullDiff = abs(bpm - target)
                val halfDiff = abs(bpm * 2 - target)
                val half = halfDiff < fullDiff
                val diff = mapOf(true to halfDiff, false to fullDiff)
                    .getValue(half)
                diff.takeIf { it <= tol }
                    ?.let { PaceTrack(song, bpm, it, half) }
            }
        }.sortedWith(
            compareBy<PaceTrack> { it.cadenceDiff }
                .thenBy { it.halfTempo }
                .thenBy { it.song.title },
        )
        return PacePlaylistResult(
            targetCadence = target,
            tolerance = tol,
            tracks = tracks.take(limit.coerceAtLeast(0)),
            analyzedCount = analyzedSongs.size,
            poolCount = pool.size,
        )
    }
}

// ---------------------------------------------------------------------------
// 时间胶囊歌单
// ---------------------------------------------------------------------------

/**
 * 一只时间胶囊：封存时的歌曲快照 + 解锁时刻。
 * 到期前界面只露名字/首数/解锁日，歌曲不可见不可播（本地实现，
 * 不加密——如实说：这是仪式感不是保险箱，备份文件里同样是明文快照）。
 */
data class TimeCapsule(
    val id: String,
    val name: String,
    val note: String = "",
    val createdAtMs: Long,
    val unlockAtMs: Long,
    val songs: List<Song> = emptyList(),
    /** 到期提醒是否已发（防重复通知；进程重启靠它去重） */
    val notified: Boolean = false,
) {
    fun isUnlocked(nowMs: Long): Boolean = nowMs >= unlockAtMs

    /** 还差多少天（向上取整，今天解锁显示 0） */
    fun daysRemaining(nowMs: Long): Long = when {
        isUnlocked(nowMs) -> 0L
        else -> (unlockAtMs - nowMs + DAY_MS - 1) / DAY_MS
    }

    companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}

object TimeCapsules {

    const val MAX_CAPSULES = 50
    const val MAX_SONGS = 500
    const val MAX_NAME_LENGTH = 60
    const val MAX_NOTE_LENGTH = 200

    /** 新建校验：名字非空、有歌、解锁时刻在未来；不满足返回 null（界面给人话） */
    fun create(
        id: String,
        name: String,
        note: String,
        songs: List<Song>,
        unlockAtMs: Long,
        nowMs: Long,
    ): TimeCapsule? {
        val cleanName = name.trim().take(MAX_NAME_LENGTH)
        val cleanSongs = songs.filter { it.id.isNotBlank() }
            .distinctBy { it.source.name to it.id }
            .take(MAX_SONGS)
        val valid = cleanName.isNotEmpty() && cleanSongs.isNotEmpty() &&
            unlockAtMs > nowMs
        valid.takeIf { it } ?: return null
        return TimeCapsule(
            id = id,
            name = cleanName,
            note = note.trim().take(MAX_NOTE_LENGTH),
            createdAtMs = nowMs,
            unlockAtMs = unlockAtMs,
            songs = cleanSongs,
        )
    }

    /** 清洗磁盘/备份数据：去重、钳制、截断，脏条目整只丢弃不拖垮全部 */
    fun sanitize(capsules: List<TimeCapsule>): List<TimeCapsule> =
        capsules
            .filter { it.id.isNotBlank() && it.name.isNotBlank() && it.unlockAtMs > 0L }
            .map { capsule ->
                capsule.copy(
                    name = capsule.name.trim().take(MAX_NAME_LENGTH),
                    note = capsule.note.trim().take(MAX_NOTE_LENGTH),
                    songs = capsule.songs.filter { it.id.isNotBlank() }
                        .distinctBy { it.source.name to it.id }
                        .take(MAX_SONGS),
                )
            }
            .filter { it.songs.isNotEmpty() }
            .distinctBy { it.id }
            .sortedBy { it.unlockAtMs }
            .take(MAX_CAPSULES)

    /** 已到期且还没提醒过的胶囊（提醒/解锁横幅共用这一份判定） */
    fun dueForReminder(capsules: List<TimeCapsule>, nowMs: Long): List<TimeCapsule> =
        capsules.filter { it.isUnlocked(nowMs) && !it.notified }
}

/**
 * 胶囊落盘/备份编解码（纯文本，与听歌日记同风格：domain 零依赖可单测）。
 * 格式：一只胶囊一块——首行 `C\tid\tname\tnote\tcreated\tunlock\tnotified`，
 * 随后每首歌一行 `S\t平台apiValue\tid\ttitle\tartist\talbum\tcover\tdurationMs`，
 * 字段转义 \\ \t \n \r。坏行跳过，坏块整只丢。
 */
object TimeCapsuleCodec {

    fun encode(capsules: List<TimeCapsule>): String = buildString {
        for (capsule in TimeCapsules.sanitize(capsules)) {
            append(
                listOf(
                    "C",
                    escape(capsule.id),
                    escape(capsule.name),
                    escape(capsule.note),
                    capsule.createdAtMs.toString(),
                    capsule.unlockAtMs.toString(),
                    mapOf(true to "1", false to "0").getValue(capsule.notified),
                ).joinToString("\t"),
            ).append('\n')
            for (song in capsule.songs) {
                append(
                    listOf(
                        "S",
                        song.source.apiValue,
                        escape(song.id),
                        escape(song.title),
                        escape(song.artist),
                        escape(song.album.orEmpty()),
                        escape(song.coverUrl.orEmpty()),
                        song.durationMs.toString(),
                        escape(song.albumId.orEmpty()),
                        escape(song.artistId.orEmpty()),
                        escape(song.platformAltId.orEmpty()),
                        song.releaseYear?.toString().orEmpty(),
                    ).joinToString("\t"),
                ).append('\n')
            }
        }
    }.trimEnd('\n')

    fun decode(raw: String?): List<TimeCapsule> {
        val body = raw?.takeIf { it.isNotBlank() } ?: return emptyList()
        val capsules = mutableListOf<TimeCapsule>()
        var current: TimeCapsule? = null
        var songs = mutableListOf<Song>()
        fun flush() {
            current?.let { capsules += it.copy(songs = songs.toList()) }
            current = null
            songs = mutableListOf()
        }
        for (line in body.lineSequence()) {
            line.takeIf { it.isNotBlank() } ?: continue
            val fields = line.split('\t')
            when (fields.firstOrNull()) {
                "C" -> {
                    flush()
                    current = parseCapsuleHeader(fields)
                }
                // 歌行只挂到当前胶囊下；无当前胶囊/坏行直接丢
                "S" -> current?.let { parseSong(fields)?.let { songs += it } }
            }
        }
        flush()
        return TimeCapsules.sanitize(capsules)
    }

    /** C 行 -> 胶囊头（歌曲后填）；字段不足返回 null（整块丢弃） */
    private fun parseCapsuleHeader(fields: List<String>): TimeCapsule? =
        fields.takeIf { it.size >= 7 }?.let {
            TimeCapsule(
                id = unescape(it[1]),
                name = unescape(it[2]),
                note = unescape(it[3]),
                createdAtMs = it[4].toLongOrNull() ?: 0L,
                unlockAtMs = it[5].toLongOrNull() ?: 0L,
                notified = it[6] == "1",
            )
        }

    /** S 行 -> 歌曲；字段不足/平台不认识返回 null */
    private fun parseSong(fields: List<String>): Song? {
        val valid = fields.takeIf { it.size >= 8 } ?: return null
        val platform = MusicPlatform.entries
            .firstOrNull { it.apiValue == valid[1] } ?: return null
        fun optionalText(index: Int): String? =
            valid.getOrNull(index)?.let { unescape(it) }?.ifBlank { null }
        return Song(
            id = unescape(valid[2]),
            title = unescape(valid[3]).ifBlank { "未命名" },
            artist = unescape(valid[4]),
            album = unescape(valid[5]).ifBlank { null },
            coverUrl = unescape(valid[6]).ifBlank { null },
            durationMs = (valid[7].toLongOrNull() ?: 0L)
                .coerceIn(0L, 24L * 60 * 60 * 1000),
            source = platform,
            albumId = optionalText(8),
            artistId = optionalText(9),
            platformAltId = optionalText(10),
            releaseYear = valid.getOrNull(11)?.toIntOrNull()
                ?.takeIf { it in 1900..2100 },
        )
    }

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\t", "\\t")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    /** 转义表：反斜杠后字符 -> 还原字符；表外原样保留反斜杠 */
    private val UNESCAPES = mapOf(
        '\\' to '\\',
        't' to '\t',
        'n' to '\n',
        'r' to '\r',
    )

    private fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            val unescaped = value.getOrNull(i + 1)
                ?.takeIf { c == '\\' }
                ?.let { UNESCAPES[it] }
            when (unescaped) {
                null -> {
                    out.append(c)
                    i++
                }
                else -> {
                    out.append(unescaped)
                    i += 2
                }
            }
        }
        return out.toString()
    }
}

// ---------------------------------------------------------------------------
// 失效歌曲：判定分类与确认后替换
// ---------------------------------------------------------------------------

/** 一首歌的解析探活结论。解析失败 ≠ 一定下架（也可能是付费/登录/网络），文案如实。 */
enum class SongHealth(val label: String) {
    /** 解析成功拿到直链 */
    PLAYABLE("可解析"),

    /** 解析失败：疑似失效（下架/付费/地区/登录态都可能），给换源候选由用户确认 */
    UNRESOLVABLE("解析失败 · 疑似失效"),

    /** 本地文件不联网探活 */
    SKIPPED_LOCAL("本地文件 · 未探活"),

    /** 番茄无直连、播放时自动跨平台换源，解析失败是预期形态不算失效 */
    SKIPPED_CROSS_SOURCE("无直连 · 播放时自动换源"),
}

object DeadSongRepair {

    /**
     * 用户确认替换后，把收藏与全部歌单里的 [old] 原地换成 [new]
     * （保持位置；某处已有 [new] 时只删 [old] 不重复插入）。
     * 最近播放不动——那是历史记录，不改写过去。
     * 返回新快照与实际替换处数；处数为 0 时快照原样。
     */
    fun replaceEverywhere(
        snapshot: LibrarySnapshot,
        old: Song,
        new: Song,
    ): Pair<LibrarySnapshot, Int> {
        sameSong(old, new).takeIf { !it } ?: return snapshot to 0
        var replaced = 0
        fun swap(songs: List<Song>): List<Song> {
            songs.any { sameSong(it, old) }.takeIf { it } ?: return songs
            replaced += songs.count { sameSong(it, old) }
            // new 顶替第一个 old 的位置，其余 old 删除；
            // 本来就有 new 时只删 old，不重复插入
            var inserted = songs.any { sameSong(it, new) }
            return songs.mapNotNull { song ->
                when {
                    !sameSong(song, old) -> song
                    inserted -> null
                    else -> new.also { inserted = true }
                }
            }.distinctBy { it.source.name to it.id }
        }
        val favorites = swap(snapshot.favorites)
        val playlists = snapshot.playlists.map { playlist ->
            swap(playlist.songs)
                .takeIf { it !== playlist.songs }
                ?.let { playlist.copy(songs = it) }
                ?: playlist
        }
        return snapshot.copy(favorites = favorites, playlists = playlists) to replaced
    }

    fun sameSong(a: Song, b: Song): Boolean = a.source == b.source && a.id == b.id

    /** 探活前分类：本地/番茄直接跳过并说明，其余才真解析 */
    fun precheck(song: Song, isLocal: Boolean): SongHealth? = when {
        isLocal -> SongHealth.SKIPPED_LOCAL
        song.source == MusicPlatform.FANQIE -> SongHealth.SKIPPED_CROSS_SOURCE
        else -> null
    }
}

// ---------------------------------------------------------------------------
// 智能续播电台：按当前歌的真实依据挑相似曲
// ---------------------------------------------------------------------------

/** 续播候选 + 依据（界面逐首展示，不装玄学） */
data class RadioTrack(
    val song: Song,
    /** 0..1 相似度；只由真实维度（歌手/BPM/调性/能量）算出 */
    val score: Float,
    val reason: String,
)

data class SmartRadioResult(
    val seed: Song,
    val tracks: List<RadioTrack>,
    /** 种子歌有没有可用分析数据；没有时只能靠同歌手，界面如实说 */
    val seedAnalyzed: Boolean,
    /** 候选池里有可用分析数据的歌数 */
    val analyzedCount: Int,
    val poolCount: Int,
)

object SmartRadio {

    const val DEFAULT_LIMIT = 10

    /**
     * 从资料库并集里挑与 [seed] 相似的歌。维度与权重：
     * 同歌手（最强信号）、BPM 接近、调性五度圈距离近、能量接近（情绪粗分）。
     * 缺哪个维度就只用剩下的重新归一——但一个真实维度都没有的歌
     * （不同歌手且双方都没分析数据）直接排除，不拿随机歌冒充相似。
     * [exclude] 是当前队列+刚续播过的歌，避免重复续同一批。
     */
    fun build(
        seed: Song,
        pool: List<Song>,
        featuresByKey: Map<String, SongAudioFeatures>,
        exclude: Set<Pair<String, String>> = emptySet(),
        limit: Int = DEFAULT_LIMIT,
    ): SmartRadioResult {
        val seedFeatures = featuresByKey[MoodRadio.featureKey(seed)]
            ?.takeIf { MoodRadio.isUsable(it) }
        val seedArtists = SongMatcher.parseArtists(seed.artist)
        val seedKey = seed.source.name to seed.id
        // 候选 = 池中除种子/排除集外的歌，附各自可用特征（无则 null）
        val candidates = pool
            .filter { song ->
                val key = song.source.name to song.id
                key != seedKey && key !in exclude
            }
            .map { song ->
                song to featuresByKey[MoodRadio.featureKey(song)]
                    ?.takeIf { MoodRadio.isUsable(it) }
            }
        val tracks = candidates
            .mapNotNull { (song, features) ->
                scoreTrack(seedArtists, seedFeatures, song, features)
            }
            .sortedWith(
                compareByDescending<RadioTrack> { it.score }
                    .thenBy { it.song.title },
            )
        // 同歌手不连排：与情绪电台同一套重排思想的轻量版（贪心避开上一首歌手）
        return SmartRadioResult(
            seed = seed,
            tracks = spreadArtists(tracks).take(limit.coerceAtLeast(0)),
            seedAnalyzed = seedFeatures != null,
            analyzedCount = candidates.count { it.second != null },
            poolCount = pool.size,
        )
    }

    /** 一个相似维度：权重 + 该维度得分（0..1）+ 达标时的人话依据 */
    private data class Dimension(
        val weight: Float,
        val score: Float,
        val reason: String?,
    )

    /**
     * 单首候选打分：维度表里有真实数据的维度才入表，缺哪个就用
     * 剩下的重新归一；一个真实维度都没有、或归一分太低，返回 null
     * （不拿随机歌冒充相似，续错风格比停下来更讨厌）。
     */
    private fun scoreTrack(
        seedArtists: Set<String>,
        seedFeatures: SongAudioFeatures?,
        song: Song,
        features: SongAudioFeatures?,
    ): RadioTrack? {
        val dimensions = listOfNotNull(
            artistDimension(seedArtists, song),
            bpmDimension(seedFeatures, features),
            keyDimension(seedFeatures, features),
            energyDimension(seedFeatures, features),
        )
        // Float 顺序累加与原实现逐位一致，不用 Double 中转改舍入
        val weights = dimensions.fold(0f) { acc, d -> acc + d.weight }
        weights.takeIf { it > 0f } ?: return null
        val weighted = dimensions
            .fold(0f) { acc, d -> acc + d.score * d.weight }
        val score = (weighted / weights).coerceIn(0f, 1f)
        score.takeIf { it >= MIN_SCORE } ?: return null
        return RadioTrack(
            song = song,
            score = score,
            reason = dimensions.mapNotNull { it.reason }
                .ifEmpty { listOf("特征接近") }
                .joinToString(" · "),
        )
    }

    private fun artistDimension(
        seedArtists: Set<String>,
        song: Song,
    ): Dimension? {
        val sameArtist = seedArtists.isNotEmpty() &&
            SongMatcher.parseArtists(song.artist)
                .intersect(seedArtists).isNotEmpty()
        return sameArtist.takeIf { it }
            ?.let { Dimension(WEIGHT_ARTIST, 1f, "同歌手") }
    }

    private fun bpmDimension(
        seedFeatures: SongAudioFeatures?,
        features: SongAudioFeatures?,
    ): Dimension? {
        val pair = seedFeatures?.takeIf { it.usableForPace }
            ?.let { seed -> features?.takeIf { it.usableForPace }?.let { seed to it } }
            ?: return null
        val (seed, candidate) = pair
        val diff = abs(seed.bpm!! - candidate.bpm!!)
        return Dimension(
            weight = WEIGHT_BPM,
            score = closeness(diff / BPM_SCALE),
            reason = (diff <= 8f).takeIf { it }
                ?.let { "BPM 接近（${candidate.bpm.roundToInt()}）" },
        )
    }

    private fun keyDimension(
        seedFeatures: SongAudioFeatures?,
        features: SongAudioFeatures?,
    ): Dimension? {
        fun confidentKey(value: SongAudioFeatures?): SongAudioFeatures? =
            value?.takeIf {
                it.hasKey &&
                    it.keyConfidence >= SongAudioFeatures.MOOD_MIN_CONFIDENCE
            }
        val pair = confidentKey(seedFeatures)
            ?.let { seed -> confidentKey(features)?.let { seed to it } }
            ?: return null
        val (seed, candidate) = pair
        val distance = fifthsDistance(
            seed.keyPc!!, seed.keyMinor,
            candidate.keyPc!!, candidate.keyMinor,
        )
        return Dimension(
            weight = WEIGHT_KEY,
            score = closeness(distance / 6f),
            reason = (distance <= 1).takeIf { it }
                ?.let { "调性相容（${keyLabel(candidate)}）" },
        )
    }

    private fun energyDimension(
        seedFeatures: SongAudioFeatures?,
        features: SongAudioFeatures?,
    ): Dimension? {
        val pair = seedFeatures
            ?.let { seed -> features?.let { seed to it } }
            ?: return null
        val energyDiff = abs(pair.first.energy - pair.second.energy)
        return Dimension(
            weight = WEIGHT_ENERGY,
            score = closeness(energyDiff),
            reason = (energyDiff <= 0.15f).takeIf { it }?.let { "能量接近" },
        )
    }

    /** 五度圈距离 0..6：相对大小调（C 大调/A 小调）距离 0，相邻五度距离 1 */
    internal fun fifthsDistance(
        pcA: Int, minorA: Boolean, pcB: Int, minorB: Boolean,
    ): Int {
        fun fifthsIndex(pc: Int, minor: Boolean): Int {
            // 小调按相对大调（+3 半音）落位；五度圈位置 = pc*7 mod 12
            val majorPc = when (minor) {
                true -> (pc + 3) % 12
                false -> pc
            }
            return (majorPc * 7) % 12
        }
        val diff = abs(fifthsIndex(pcA, minorA) - fifthsIndex(pcB, minorB))
        return min(diff, 12 - diff)
    }

    private fun keyLabel(features: SongAudioFeatures): String =
        "${SongAudioFeatures.KEY_NAMES[features.keyPc!!]} " +
            mapOf(true to "小调", false to "大调").getValue(features.keyMinor)

    private fun closeness(normalizedDiff: Float): Float =
        (1f - normalizedDiff.coerceIn(0f, 1f)).coerceIn(0f, 1f)

    private fun spreadArtists(tracks: List<RadioTrack>): List<RadioTrack> {
        tracks.takeIf { it.size > 2 } ?: return tracks
        val remaining = tracks.toMutableList()
        val out = ArrayList<RadioTrack>(tracks.size)
        var lastArtist: String? = null
        while (remaining.isNotEmpty()) {
            val index = remaining.indexOfFirst { it.song.artist != lastArtist }
                .takeIf { it >= 0 } ?: 0
            val next = remaining.removeAt(index)
            out += next
            lastArtist = next.song.artist
        }
        return out
    }

    private const val WEIGHT_ARTIST = 0.4f
    private const val WEIGHT_BPM = 0.25f
    private const val WEIGHT_KEY = 0.2f
    private const val WEIGHT_ENERGY = 0.15f
    private const val BPM_SCALE = 40f
    private const val MIN_SCORE = 0.45f
}
