package com.yieyu.core.domain.model

/**
 * 听歌统计（本地）：一首歌累计被「有效播放」了几次、真正听了多久。
 *
 * [song] 存快照（理由同 [UserPlaylist.songs]）：统计页要能直接点播，
 * 只存 id 的话下架/换封面后榜单就变成一堆空条目。
 */
data class SongPlayStat(
    val song: Song,
    /** 有效播放次数（判定见 [ListeningStatsLogic.isEffectivePlay]） */
    val playCount: Int = 0,
    /** 累计实际收听时长（毫秒，按播放进度折算，倍速会放大） */
    val listenedMs: Long = 0L,
    val lastPlayedAt: Long = 0L,
)

/** 一天的汇总。[dayStartMs] 是本地时区当天 00:00 的 epoch 毫秒，由调用方算好传入。 */
data class DayPlayStat(
    val dayStartMs: Long,
    val listenedMs: Long = 0L,
    val playCount: Int = 0,
    /**
     * 深夜（23:00–04:59）收听时长，成就「夜猫子」的数据源。
     * 只从带时段记录的版本起累积，之前的历史是 0——不回填、不猜。
     */
    val nightListenedMs: Long = 0L,
    /** 清晨（05:00–07:59）收听时长，成就「早起的鸟儿」的数据源，口径同上 */
    val morningListenedMs: Long = 0L,
)

/** 统计全量快照：按歌 + 按天两份聚合，不存逐次事件（隐私与体积都更友好）。 */
data class ListeningStatsSnapshot(
    val songs: List<SongPlayStat> = emptyList(),
    val days: List<DayPlayStat> = emptyList(),
) {
    val totalListenedMs: Long get() = songs.sumOf { it.listenedMs }
    val totalPlayCount: Int get() = songs.sumOf { it.playCount }

    companion object {
        /** 按歌聚合上限：超出时淘汰最久没听的（榜单只关心头部） */
        const val MAX_SONGS = 2_000

        /** 按天保留天数：周视图只需要 7 天，留一年给以后做月/年视图 */
        const val MAX_DAYS = 400
    }
}

/** 一位歌手的聚合（由按歌统计派生，不单独落盘） */
data class ArtistPlayStat(
    val artist: String,
    val playCount: Int,
    val listenedMs: Long,
    val songCount: Int,
)

/**
 * 统计的全部纯逻辑：有效播放判定、结算合并、榜单、周视图。
 *
 * 放 domain 是为了能在纯 JVM 上单测——「听了 29 秒算不算一次」这类边界
 * 不该靠真机手感验证。
 */
object ListeningStatsLogic {

    /** 有效播放的绝对门槛：听满 30 秒 */
    const val EFFECTIVE_MIN_MS = 30_000L

    /** 有效播放的相对门槛：听满整曲 50%（短曲/间奏也算，但有下限防误触） */
    const val EFFECTIVE_RATIO = 0.5

    /** 相对门槛的下限：5 秒的铃声听一半不算一次有效播放 */
    const val EFFECTIVE_RATIO_FLOOR_MS = 10_000L

    /**
     * 一次连续收听算不算「有效播放」：
     * 听满 [EFFECTIVE_MIN_MS]，或听满整曲一半且至少 [EFFECTIVE_RATIO_FLOOR_MS]。
     * 时长未知（0）时只认绝对门槛。
     */
    fun isEffectivePlay(listenedMs: Long, durationMs: Long): Boolean {
        if (listenedMs >= EFFECTIVE_MIN_MS) return true
        if (durationMs <= 0L) return false
        return listenedMs >= EFFECTIVE_RATIO_FLOOR_MS &&
            listenedMs.toDouble() >= durationMs * EFFECTIVE_RATIO
    }

    private fun keyOf(song: Song): Pair<String, String> = song.source.apiValue to song.id

    /**
     * 结算一段收听：把 [listenedDeltaMs] 与（可选的）一次有效播放并进快照。
     *
     * 调用方负责节流（切歌/暂停/每 30 秒检查点），这里只保证合并语义：
     * 同歌更新快照与最近时间、按天累加、超限淘汰最久没听的歌与最旧的天。
     */
    /** 深夜时段：23:00–04:59（本地小时） */
    fun isNightHour(hourOfDay: Int): Boolean = hourOfDay >= 23 || hourOfDay in 0..4

    /** 清晨时段：05:00–07:59（本地小时） */
    fun isMorningHour(hourOfDay: Int): Boolean = hourOfDay in 5..7

    fun applyListening(
        snapshot: ListeningStatsSnapshot,
        song: Song,
        listenedDeltaMs: Long,
        effectivePlay: Boolean,
        dayStartMs: Long,
        nowMs: Long,
        /** 本地小时 0..23；-1 = 调用方没给，时段时长不记（不猜） */
        hourOfDay: Int = -1,
    ): ListeningStatsSnapshot {
        if (song.id.isBlank()) return snapshot
        val delta = listenedDeltaMs.coerceAtLeast(0L)
        if (delta == 0L && !effectivePlay) return snapshot

        val key = keyOf(song)
        val existing = snapshot.songs.firstOrNull { keyOf(it.song) == key }
        val updated = SongPlayStat(
            // 快照以最新一次为准（封面/专辑名可能被平台修正过）
            song = song,
            playCount = (existing?.playCount ?: 0) + if (effectivePlay) 1 else 0,
            listenedMs = (existing?.listenedMs ?: 0L) + delta,
            lastPlayedAt = maxOf(existing?.lastPlayedAt ?: 0L, nowMs),
        )
        val songs = (listOf(updated) + snapshot.songs.filterNot { keyOf(it.song) == key })
            .sortedByDescending { it.lastPlayedAt }
            .take(ListeningStatsSnapshot.MAX_SONGS)

        val day = snapshot.days.firstOrNull { it.dayStartMs == dayStartMs }
        val updatedDay = DayPlayStat(
            dayStartMs = dayStartMs,
            listenedMs = (day?.listenedMs ?: 0L) + delta,
            playCount = (day?.playCount ?: 0) + if (effectivePlay) 1 else 0,
            nightListenedMs = (day?.nightListenedMs ?: 0L) +
                if (isNightHour(hourOfDay)) delta else 0L,
            morningListenedMs = (day?.morningListenedMs ?: 0L) +
                if (isMorningHour(hourOfDay)) delta else 0L,
        )
        val days = (listOf(updatedDay) + snapshot.days.filterNot { it.dayStartMs == dayStartMs })
            .sortedByDescending { it.dayStartMs }
            .take(ListeningStatsSnapshot.MAX_DAYS)

        return ListeningStatsSnapshot(songs = songs, days = days)
    }

    /** 清洗外部/磁盘数据：去空 id、去重、数值钳制、截断 */
    fun sanitize(snapshot: ListeningStatsSnapshot): ListeningStatsSnapshot =
        ListeningStatsSnapshot(
            songs = snapshot.songs
                .filter { it.song.id.isNotBlank() }
                .map {
                    it.copy(
                        playCount = it.playCount.coerceAtLeast(0),
                        listenedMs = it.listenedMs.coerceAtLeast(0L),
                        lastPlayedAt = it.lastPlayedAt.coerceAtLeast(0L),
                    )
                }
                .distinctBy { keyOf(it.song) }
                .sortedByDescending { it.lastPlayedAt }
                .take(ListeningStatsSnapshot.MAX_SONGS),
            days = snapshot.days
                .filter { it.dayStartMs > 0L }
                .map {
                    it.copy(
                        listenedMs = it.listenedMs.coerceAtLeast(0L),
                        playCount = it.playCount.coerceAtLeast(0),
                        nightListenedMs = it.nightListenedMs
                            .coerceIn(0L, it.listenedMs.coerceAtLeast(0L)),
                        morningListenedMs = it.morningListenedMs
                            .coerceIn(0L, it.listenedMs.coerceAtLeast(0L)),
                    )
                }
                .distinctBy { it.dayStartMs }
                .sortedByDescending { it.dayStartMs }
                .take(ListeningStatsSnapshot.MAX_DAYS),
        )

    /** 最常听的歌：先比有效次数，再比收听时长，最后比最近 */
    fun topSongs(snapshot: ListeningStatsSnapshot, limit: Int = 20): List<SongPlayStat> =
        snapshot.songs
            .filter { it.playCount > 0 }
            .sortedWith(
                compareByDescending<SongPlayStat> { it.playCount }
                    .thenByDescending { it.listenedMs }
                    .thenByDescending { it.lastPlayedAt },
            )
            .take(limit.coerceAtLeast(0))

    /**
     * 最常听的歌手。歌曲的 artist 是「/」拼的展示串，这里按「/」拆开逐个计：
     * 合唱曲给每位歌手都记一次（榜单语义是「这位歌手出现过几次」），
     * 代价是歌手名本身带「/」时会被拆错——展示串没有结构信息，这是已知取舍。
     */
    fun topArtists(snapshot: ListeningStatsSnapshot, limit: Int = 10): List<ArtistPlayStat> {
        val byArtist = LinkedHashMap<String, ArtistPlayStat>()
        for (stat in snapshot.songs) {
            if (stat.playCount <= 0) continue
            val names = stat.song.artist.split('/').map { it.trim() }
                .filter { it.isNotEmpty() }.distinct()
                .ifEmpty { listOf("未知歌手") }
            for (name in names) {
                val old = byArtist[name]
                byArtist[name] = ArtistPlayStat(
                    artist = name,
                    playCount = (old?.playCount ?: 0) + stat.playCount,
                    listenedMs = (old?.listenedMs ?: 0L) + stat.listenedMs,
                    songCount = (old?.songCount ?: 0) + 1,
                )
            }
        }
        return byArtist.values
            .sortedWith(
                compareByDescending<ArtistPlayStat> { it.playCount }
                    .thenByDescending { it.listenedMs },
            )
            .take(limit.coerceAtLeast(0))
    }

    /**
     * 周视图数据：[dayStarts] 是调用方按本地时区算好的 7 个「当天 00:00」
     * （从旧到新）。不用固定 86400000ms 往前推——夏令时切换日不是 24 小时。
     * 没有记录的天补 0，柱状图才不会缺柱。
     */
    fun weekSeries(
        snapshot: ListeningStatsSnapshot,
        dayStarts: List<Long>,
    ): List<DayPlayStat> {
        val byDay = snapshot.days.associateBy { it.dayStartMs }
        return dayStarts.map { start -> byDay[start] ?: DayPlayStat(dayStartMs = start) }
    }
}
