package com.yieyu.core.domain.model

/**
 * 一枚听歌成就徽章。[current]/[target] 是同一单位的真实统计值，
 * 未解锁时界面显示进度，解锁了显示达成——不预发、不假装。
 */
data class Achievement(
    val id: String,
    val title: String,
    val description: String,
    val current: Long,
    val target: Long,
    val unit: String,
) {
    val unlocked: Boolean get() = current >= target

    /** 0..1 进度（current 超过 target 时封顶） */
    val progress: Float
        get() = if (target <= 0L) 1f
        else (current.toDouble() / target).toFloat().coerceIn(0f, 1f)
}

/**
 * 听歌成就：全部由本地听歌统计快照真实派生，不单独记账、
 * 不联网。统计被清空，成就随之回到未解锁——账实相符。
 *
 * 深夜/清晨时长只从带时段记录的版本起累积（见
 * [DayPlayStat.nightListenedMs]），老历史不回填，界面会如实标注。
 */
object AchievementsLogic {

    /** 计入「听歌日」的最低收听时长（路过点开不算一天） */
    const val ACTIVE_DAY_MIN_MS = 60_000L

    /**
     * 评估全部徽章。[recentDayStarts] 是调用方按本地时区算好的
     * 「今天、昨天…」00:00 列表（新→旧），连续天数以它为准
     * （不用固定 86400000ms 推，夏令时切换日不是 24 小时）。
     * 今天还没听够时从昨天起算，不在午夜刚过就把连续天数清零。
     */
    fun evaluate(
        snapshot: ListeningStatsSnapshot,
        recentDayStarts: List<Long>,
    ): List<Achievement> {
        val totalPlays = snapshot.totalPlayCount.toLong()
        val totalMinutes = snapshot.totalListenedMs / 60_000L
        val distinctSongs = snapshot.songs.count { it.playCount > 0 }.toLong()
        val distinctArtists = ListeningStatsLogic.topArtists(snapshot, Int.MAX_VALUE)
            .size.toLong()
        val distinctPlatforms = snapshot.songs
            .filter { it.playCount > 0 }
            .map { it.song.source }
            .distinct()
            .size.toLong()
        val topSongPlays = snapshot.songs.maxOfOrNull { it.playCount }?.toLong() ?: 0L
        val nightMinutes = snapshot.days.sumOf { it.nightListenedMs } / 60_000L
        val morningMinutes = snapshot.days.sumOf { it.morningListenedMs } / 60_000L
        val activeDays = snapshot.days
            .count { it.listenedMs >= ACTIVE_DAY_MIN_MS }
            .toLong()
        val busiestDayMinutes =
            (snapshot.days.maxOfOrNull { it.listenedMs } ?: 0L) / 60_000L
        val streak = streakDays(snapshot, recentDayStarts).toLong()

        return listOf(
            badge("first_song", "初来乍到", "有效听满第一首歌", totalPlays, 1, "首"),
            badge("plays_100", "百听不厌", "累计有效听满 100 首", totalPlays, 100, "首"),
            badge("plays_500", "耳机常客", "累计有效听满 500 首", totalPlays, 500, "首"),
            badge("plays_1000", "千曲过耳", "累计有效听满 1000 首", totalPlays, 1_000, "首"),
            badge("plays_5000", "行走的曲库", "累计有效听满 5000 首", totalPlays, 5_000, "首"),
            badge("hours_10", "十小时陪伴", "累计收听 10 小时", totalMinutes, 10 * 60, "分钟"),
            badge("hours_50", "五十小时陪伴", "累计收听 50 小时", totalMinutes, 50 * 60, "分钟"),
            badge("hours_100", "百小时陪伴", "累计收听 100 小时", totalMinutes, 100 * 60, "分钟"),
            badge("hours_500", "五百小时陪伴", "累计收听 500 小时", totalMinutes, 500 * 60, "分钟"),
            badge("streak_3", "三日之约", "连续 3 天听歌", streak, 3, "天"),
            badge("streak_7", "一周不断", "连续 7 天听歌", streak, 7, "天"),
            badge("streak_30", "月度常客", "连续 30 天听歌", streak, 30, "天"),
            badge("streak_100", "百日听歌", "连续 100 天听歌", streak, 100, "天"),
            badge("active_30", "三十个日子", "累计 30 天听过歌", activeDays, 30, "天"),
            badge("night_1h", "夜猫子", "深夜（23 点后）累计听 1 小时", nightMinutes, 60, "分钟"),
            badge("night_10h", "深夜电台", "深夜累计听 10 小时", nightMinutes, 10 * 60, "分钟"),
            badge("night_50h", "夜的守望者", "深夜累计听 50 小时", nightMinutes, 50 * 60, "分钟"),
            badge("morning_1h", "早起的鸟儿", "清晨（5–8 点）累计听 1 小时", morningMinutes, 60, "分钟"),
            badge("morning_10h", "晨光歌单", "清晨累计听 10 小时", morningMinutes, 10 * 60, "分钟"),
            badge(
                "busiest_day", "听歌马拉松", "单日收听满 3 小时",
                busiestDayMinutes, 3 * 60, "分钟",
            ),
            badge(
                "top_song_50", "单曲循环王", "同一首歌有效听满 50 次",
                topSongPlays, 50, "次",
            ),
            badge(
                "songs_100", "曲库探索者", "听过 100 首不同的歌",
                distinctSongs, 100, "首",
            ),
            badge(
                "songs_500", "曲库探险家", "听过 500 首不同的歌",
                distinctSongs, 500, "首",
            ),
            badge(
                "artists_50", "歌手图鉴", "听过 50 位不同歌手",
                distinctArtists, 50, "位",
            ),
            badge(
                "platforms_4", "全平台漫游", "在 4 个平台听过歌",
                distinctPlatforms, 4, "个平台",
            ),
        )
    }

    /** 当前连续听歌天数（口径见 [evaluate]） */
    fun streakDays(
        snapshot: ListeningStatsSnapshot,
        recentDayStarts: List<Long>,
    ): Int {
        if (recentDayStarts.isEmpty()) return 0
        val listenedByDay = snapshot.days.associate { it.dayStartMs to it.listenedMs }
        var index = 0
        if ((listenedByDay[recentDayStarts[0]] ?: 0L) < ACTIVE_DAY_MIN_MS) {
            index = 1
        }
        var streak = 0
        while (index < recentDayStarts.size) {
            val listened = listenedByDay[recentDayStarts[index]] ?: 0L
            if (listened < ACTIVE_DAY_MIN_MS) break
            streak++
            index++
        }
        return streak
    }

    private fun badge(
        id: String,
        title: String,
        description: String,
        current: Long,
        target: Long,
        unit: String,
    ): Achievement = Achievement(
        id = id,
        title = title,
        description = description,
        current = current.coerceAtLeast(0L),
        target = target,
        unit = unit,
    )
}
