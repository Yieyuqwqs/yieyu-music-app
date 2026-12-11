package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.ArtistSummary
import com.yieyu.core.domain.model.DayPlayStat
import com.yieyu.core.domain.model.DiaryEntry
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.PlayRecord
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 资料库可视化的全部纯逻辑：封面墙 / 时间线回放 / 歌手关系图 /
 * 心情日历 / 歌单封面裁剪。放 domain 是为了能在纯 JVM 上单测，
 * 界面只负责画，不在这里之外再算一份。
 *
 * 共同口径：只用真实数据（收藏、歌单、最近播放、听歌统计、日记），
 * 没有的数据如实为空，绝不为了画面好看编造条目。
 */

// ---------------------------------------------------------------- 封面墙

object CoverWall {

    enum class Kind { PLAYLIST, FAVORITE }

    data class Tile(
        val key: String,
        val kind: Kind,
        val title: String,
        val subtitle: String,
        val coverUrl: String?,
        /** 歌单砖点按进歌单；收藏砖为 null */
        val playlistId: String? = null,
        /** 收藏砖点按播放；歌单砖为 null */
        val song: Song? = null,
        /** 瀑布墙高宽比（纯排版，由 key 确定性派生，滚动时不跳） */
        val aspectRatio: Float,
    )

    /** 墙的砖数上限：懒加载 + 采样解码下足够大，再多只是拖慢首帧拼装 */
    const val MAX_TILES = 600

    private val ASPECTS = floatArrayOf(0.78f, 1f, 1f, 1.24f)

    fun tiles(snapshot: LibrarySnapshot): List<Tile> {
        val playlists = snapshot.playlists.map { playlist ->
            Tile(
                key = "playlist:${playlist.id}",
                kind = Kind.PLAYLIST,
                title = playlist.name,
                subtitle = "${playlist.songs.size} 首",
                coverUrl = playlist.coverUrl,
                playlistId = playlist.id,
                aspectRatio = aspectOf("playlist:${playlist.id}"),
            )
        }
        val favorites = snapshot.favorites.map { song ->
            Tile(
                key = "song:${song.source.name}:${song.id}",
                kind = Kind.FAVORITE,
                title = song.title,
                subtitle = song.artist,
                coverUrl = song.coverUrl,
                song = song,
                aspectRatio = aspectOf("song:${song.source.name}:${song.id}"),
            )
        }
        return (playlists + favorites).take(MAX_TILES)
    }

    /** 同一 key 永远同一个高宽比：列表回收重组时砖高不变，滚动不跳 */
    fun aspectOf(key: String): Float =
        ASPECTS[(key.hashCode() and Int.MAX_VALUE) % ASPECTS.size]
}

// ------------------------------------------------------------ 时间线回放

object TimelineReplay {

    data class Event(
        val song: Song,
        /** 这首歌最近一次被播放的时刻 */
        val atMs: Long,
        /** 累计有效播放次数（统计里有才有；只有最近播放记录时为 null，不编） */
        val playCount: Int? = null,
        val listenedMs: Long? = null,
    )

    /**
     * 时间线事件（旧 → 新）。
     *
     * 数据边界如实：最近播放只保留最近 [LibrarySnapshot.MAX_RECENTS] 条且
     * 同曲只留最近一次，统计按歌聚合只留 lastPlayedAt——所以时间线上
     * 每首歌只出现一次，位置是它最近一次被听的时刻，不是逐次播放流水。
     * 两份数据按「平台+id」合并，取更晚的时刻。
     */
    fun events(
        recents: List<PlayRecord>,
        stats: ListeningStatsSnapshot,
    ): List<Event> {
        val byKey = LinkedHashMap<Pair<MusicPlatform, String>, Event>()
        for (stat in stats.songs) {
            if (stat.lastPlayedAt <= 0L || stat.song.id.isBlank()) continue
            byKey[stat.song.source to stat.song.id] = Event(
                song = stat.song,
                atMs = stat.lastPlayedAt,
                playCount = stat.playCount.takeIf { it > 0 },
                listenedMs = stat.listenedMs.takeIf { it > 0L },
            )
        }
        for (record in recents) {
            if (record.playedAt <= 0L || record.song.id.isBlank()) continue
            val key = record.song.source to record.song.id
            val old = byKey[key]
            byKey[key] = Event(
                song = record.song,
                atMs = maxOf(record.playedAt, old?.atMs ?: 0L),
                playCount = old?.playCount,
                listenedMs = old?.listenedMs,
            )
        }
        return byKey.values.sortedBy { it.atMs }
    }

    /** 拖动进度 0..1 对应的事件下标；空列表返回 -1 */
    fun indexAtFraction(events: List<Event>, fraction: Float): Int {
        if (events.isEmpty()) return -1
        val clamped = fraction.coerceIn(0f, 1f)
        return (clamped * (events.size - 1)).toInt()
            .coerceIn(0, events.size - 1)
    }

    /** 事件在时间轴上的位置 0..1（按真实时刻分布，不是等距） */
    fun fractionOf(events: List<Event>, index: Int): Float {
        if (events.size <= 1 || index !in events.indices) return 0f
        val span = events.last().atMs - events.first().atMs
        if (span <= 0L) return index.toFloat() / (events.size - 1)
        return ((events[index].atMs - events.first().atMs).toDouble() / span)
            .toFloat().coerceIn(0f, 1f)
    }

    /** 离目标时刻最近的事件下标（拖动时间轴时吸附）；空列表返回 -1 */
    fun nearestIndex(events: List<Event>, atMs: Long): Int {
        if (events.isEmpty()) return -1
        var best = 0
        var bestDiff = Long.MAX_VALUE
        for ((index, event) in events.withIndex()) {
            val diff = kotlin.math.abs(event.atMs - atMs)
            if (diff < bestDiff) {
                bestDiff = diff
                best = index
            }
        }
        return best
    }
}

// ------------------------------------------------------------ 歌手关系图

object ArtistRelationGraph {

    enum class EdgeKind { COLLABORATION, SAME_ALBUM }

    data class Node(
        val name: String,
        /** 平台歌手 id（只有第一位歌手可能有；没有靠名字进歌手页） */
        val artistId: String? = null,
        val platform: MusicPlatform = MusicPlatform.NETEASE,
        /** 在资料库歌曲里出现的次数（节点大小依据） */
        val appearances: Int = 1,
        val avatarUrl: String? = null,
    )

    data class Edge(
        val a: String,
        val b: String,
        val kind: EdgeKind,
        /** 合作首数 / 同专辑张数 */
        val weight: Int,
    ) {
        val label: String
            get() = when (kind) {
                EdgeKind.COLLABORATION -> "合作 $weight 首"
                EdgeKind.SAME_ALBUM -> "同专辑 $weight 张"
            }
    }

    data class Graph(val nodes: List<Node>, val edges: List<Edge>) {
        val isEmpty: Boolean get() = nodes.isEmpty()
    }

    const val MAX_NODES = 14

    /**
     * 从资料库歌曲派生关系：同一首歌里的歌手 = 合作边；
     * 出现在同一张专辑（专辑 id 优先、无 id 用「平台+专辑名」）里的
     * 不同歌手 = 同专辑边。歌手名来自展示串按「/、&」拆（与相似歌手
     * 派生同口径，歌手名本身带分隔符时可能拆错——已知取舍，界面明说）。
     * 只保留出现次数最高的一批节点，图才看得清；孤立节点（无边）不画。
     */
    fun fromSongs(songs: List<Song>, maxNodes: Int = MAX_NODES): Graph {
        val appearances = LinkedHashMap<String, Node>()
        val collaboration = LinkedHashMap<Pair<String, String>, Int>()
        val albumArtists = LinkedHashMap<String, LinkedHashSet<String>>()

        for (song in songs) {
            val names = artistNames(song)
            for (name in names) {
                val old = appearances[name]
                appearances[name] = Node(
                    name = name,
                    // 第一位歌手的 id 是结构化数据，其余只有名字
                    artistId = old?.artistId
                        ?: song.artistId?.takeIf { names.firstOrNull() == name },
                    platform = old?.platform ?: song.source,
                    appearances = (old?.appearances ?: 0) + 1,
                )
            }
            for (i in names.indices) {
                for (j in i + 1 until names.size) {
                    val key = edgeKey(names[i], names[j])
                    collaboration[key] = (collaboration[key] ?: 0) + 1
                }
            }
            val albumKey = albumKeyOf(song)
            if (albumKey != null) {
                albumArtists.getOrPut(albumKey) { LinkedHashSet() }.addAll(names)
            }
        }

        val sameAlbum = LinkedHashMap<Pair<String, String>, Int>()
        for ((_, names) in albumArtists) {
            val list = names.toList()
            for (i in list.indices) {
                for (j in i + 1 until list.size) {
                    val key = edgeKey(list[i], list[j])
                    // 已有合作边的 pair 不再叠同专辑边：一条边一种依据，说得清
                    if (key !in collaboration) {
                        sameAlbum[key] = (sameAlbum[key] ?: 0) + 1
                    }
                }
            }
        }

        val edges = (collaboration.map { (key, weight) ->
            Edge(key.first, key.second, EdgeKind.COLLABORATION, weight)
        } + sameAlbum.map { (key, weight) ->
            Edge(key.first, key.second, EdgeKind.SAME_ALBUM, weight)
        }).sortedWith(
            compareByDescending<Edge> { it.weight }.thenBy { it.a }.thenBy { it.b },
        )

        val connected = edges.flatMap { listOf(it.a, it.b) }.toSet()
        val nodes = appearances.values
            .filter { it.name in connected }
            .sortedWith(
                compareByDescending<Node> { it.appearances }.thenBy { it.name },
            )
            .take(maxNodes.coerceAtLeast(0))
        val kept = nodes.map { it.name }.toSet()
        return Graph(
            nodes = nodes,
            edges = edges.filter { it.a in kept && it.b in kept },
        )
    }

    /**
     * 歌手页关系图：中心是本人，周围是相似歌手派生出的合作歌手
     * （复用 [SimilarArtists] 的真实合作数据，relation 文案原样保留）。
     */
    fun fromSimilar(
        centerName: String,
        centerId: String?,
        platform: MusicPlatform,
        similar: List<ArtistSummary>,
    ): Graph {
        val center = centerName.trim()
        if (center.isEmpty() || similar.isEmpty()) return Graph(emptyList(), emptyList())
        val nodes = listOf(
            Node(name = center, artistId = centerId, platform = platform, appearances = similar.size + 1),
        ) + similar.map { summary ->
            Node(
                name = summary.name,
                artistId = summary.id,
                platform = summary.source,
                appearances = cooperationCount(summary.relation),
                avatarUrl = summary.avatarUrl,
            )
        }
        val edges = similar.map { summary ->
            Edge(
                a = center,
                b = summary.name,
                kind = EdgeKind.COLLABORATION,
                weight = cooperationCount(summary.relation),
            )
        }
        return Graph(nodes = nodes, edges = edges)
    }

    /** 「合作 3 首」→ 3；认不出按 1（边还在，只是粗细没依据时不夸张） */
    fun cooperationCount(relation: String?): Int =
        relation?.filter { it.isDigit() }?.toIntOrNull()?.coerceAtLeast(1) ?: 1

    /**
     * 确定性布局（归一化坐标 0..1）：出现最多者居中，其余按权重
     * 顺时针排在圆环上。同一份数据永远同一张图，不用力导向模拟
     * ——省电、不抖、位置可单测。
     */
    fun layout(graph: Graph): Map<String, Pair<Float, Float>> {
        if (graph.nodes.isEmpty()) return emptyMap()
        val sorted = graph.nodes.sortedWith(
            compareByDescending<Node> { it.appearances }.thenBy { it.name },
        )
        val result = LinkedHashMap<String, Pair<Float, Float>>()
        result[sorted.first().name] = 0.5f to 0.5f
        val ring = sorted.drop(1)
        ring.forEachIndexed { index, node ->
            val angle = -PI / 2 + 2 * PI * index / ring.size.coerceAtLeast(1)
            // 权重高者离中心近一点，层次一眼可读
            val radius = 0.34f + 0.08f * (index.toFloat() / ring.size.coerceAtLeast(1))
            result[node.name] = (0.5f + radius * cos(angle).toFloat()) to
                (0.5f + radius * sin(angle).toFloat())
        }
        return result
    }

    private fun artistNames(song: Song): List<String> =
        song.artist.split("/", "、", "&")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun albumKeyOf(song: Song): String? {
        val albumId = song.albumId?.takeIf { it.isNotBlank() }
        if (albumId != null) return "${song.source.name}:id:$albumId"
        val album = song.album?.takeIf { it.isNotBlank() } ?: return null
        return "${song.source.name}:name:$album"
    }

    private fun edgeKey(a: String, b: String): Pair<String, String> =
        if (a <= b) a to b else b to a
}

// -------------------------------------------------------------- 心情日历

object MoodCalendar {

    data class Cell(
        /** 当地 00:00 epoch 毫秒；null = 月历补位空格 */
        val dayStartMs: Long?,
        val entry: DiaryEntry? = null,
        val stat: DayPlayStat? = null,
        /** 当月内收听强度 0..1（格子底色深浅依据；无统计为 0） */
        val intensity: Float = 0f,
    ) {
        val hasNote: Boolean get() = !entry?.moodNote.isNullOrBlank()
        val hasData: Boolean
            get() = entry != null || (stat != null && (stat.listenedMs > 0L || stat.playCount > 0))
    }

    /**
     * 把月历格子（调用方按本地时区算好的 dayStart，补位为 null）与
     * 日记/统计合并。强度按当月最大值归一——只表达「这个月里哪天听得多」，
     * 不跨月比较、不把听歌量翻译成心情好坏。
     */
    fun cells(
        gridDayStarts: List<Long?>,
        entries: List<DiaryEntry>,
        statsDays: List<DayPlayStat>,
    ): List<Cell> {
        val entryByDay = entries.associateBy { it.dayStartMs }
        val statByDay = statsDays.associateBy { it.dayStartMs }
        val maxListened = gridDayStarts
            .mapNotNull { it?.let { day -> statByDay[day]?.listenedMs } }
            .maxOrNull() ?: 0L
        return gridDayStarts.map { dayStart ->
            if (dayStart == null) {
                Cell(dayStartMs = null)
            } else {
                val stat = statByDay[dayStart]
                Cell(
                    dayStartMs = dayStart,
                    entry = entryByDay[dayStart],
                    stat = stat,
                    intensity = if (maxListened > 0L && stat != null) {
                        (stat.listenedMs.toDouble() / maxListened).toFloat()
                            .coerceIn(0f, 1f)
                    } else {
                        0f
                    },
                )
            }
        }
    }

    /**
     * 心情句的效价粗估（-1..1）：复用歌词情绪词典对用户自己写的话
     * 做关键词打分。没有命中词返回 null——宁可不标，也不猜心情；
     * 界面必须标注这是关键词粗估，不是情绪识别。
     */
    fun noteValence(note: String): Float? {
        val text = note.trim()
        if (text.isEmpty()) return null
        val inputs = EmotionCurve.buildInputs(
            lines = listOf(LyricLine(timeMs = 0L, text = text)),
            durationMs = 60_000L,
            waveformPeaks = FloatArray(0),
            segmentCount = 4,
        )
        val hitSegments = inputs.segments.filter { it.keywordHits > 0 }
        if (hitSegments.isEmpty()) return null
        return hitSegments.map { it.valence }.average().toFloat()
            .coerceIn(-1f, 1f)
    }
}

// ---------------------------------------------------------- 歌单封面裁剪

object PlaylistCoverCrop {

    /** 裁剪结果边长（px）：封面展示最大约 360dp，512 足够且文件小 */
    const val OUTPUT_EDGE_PX = 512

    /** 解码采样上限边长：选图先降到这个量级再裁，防大图 OOM */
    const val DECODE_EDGE_PX = 1600

    data class Square(val left: Int, val top: Int, val size: Int)

    /** BitmapFactory 采样率（2 的幂）：长边降到 target 的 2 倍以内 */
    fun sampleSize(srcWidth: Int, srcHeight: Int, targetEdge: Int): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || targetEdge <= 0) return 1
        var sample = 1
        while (maxOf(srcWidth, srcHeight) / (sample * 2) >= targetEdge) {
            sample *= 2
        }
        return sample
    }

    /**
     * 正方形裁剪框：[zoom] 1 = 取满短边，越大取越小一块；
     * [panX]/[panY] 是裁剪中心相对图片中心的偏移（以可移动范围为 1，
     * 超出自动钳制，框永远在图内）。
     */
    fun square(
        srcWidth: Int,
        srcHeight: Int,
        zoom: Float,
        panX: Float,
        panY: Float,
    ): Square {
        val width = srcWidth.coerceAtLeast(1)
        val height = srcHeight.coerceAtLeast(1)
        val size = (min(width, height) / zoom.coerceIn(1f, 4f)).toInt()
            .coerceIn(1, min(width, height))
        val maxLeft = width - size
        val maxTop = height - size
        val left = (maxLeft / 2f + panX.coerceIn(-1f, 1f) * maxLeft / 2f)
            .toInt().coerceIn(0, maxLeft)
        val top = (maxTop / 2f + panY.coerceIn(-1f, 1f) * maxTop / 2f)
            .toInt().coerceIn(0, maxTop)
        return Square(left = left, top = top, size = size)
    }
}
