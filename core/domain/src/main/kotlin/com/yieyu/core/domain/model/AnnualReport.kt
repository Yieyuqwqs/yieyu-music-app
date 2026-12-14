package com.yieyu.core.domain.model

/** 年度听歌报告（本地统计派生，纯逻辑可单测）。 */
data class AnnualReport(
    val year: Int,
    /** 该年内逐日记录汇总的收听时长（毫秒） */
    val listenedMs: Long = 0L,
    /** 该年内逐日记录汇总的有效播放次数 */
    val playCount: Int = 0,
    /** 该年内有收听记录的天数 */
    val activeDays: Int = 0,
    /** 该年内最长连续收听天数（按调用方给的日界序列判定连续） */
    val longestStreakDays: Int = 0,
    /** 12 个月的收听时长（毫秒），下标 0 = 1 月；无记录的月为 0 */
    val monthlyListenedMs: List<Long> = List(12) { 0L },
    /** 收听最久的月份下标（0-based）；全年无记录时为 -1 */
    val busiestMonthIndex: Int = -1,
    /** 该年内听得最久的一天；无记录时为 null */
    val busiestDay: DayPlayStat? = null,
    /** 该年内第一天有记录的日界（epoch 毫秒）；无记录时为 null */
    val firstActiveDayStartMs: Long? = null,
    /** 该年内听过的歌按累计次数排的头部（口径见类注释） */
    val topSongs: List<SongPlayStat> = emptyList(),
    /** 该年内听过的歌手按累计次数排的头部（口径同上） */
    val topArtists: List<ArtistPlayStat> = emptyList(),
    /** 该年内听过的不同歌曲数（按 lastPlayedAt 落在该年计） */
    val distinctSongsHeard: Int = 0,
) {
    /** 全年没有任何逐日记录 = 如实空态，UI 不生成分享图 */
    val hasData: Boolean get() = activeDays > 0 && (listenedMs > 0L || playCount > 0)

    /** 榜单次数是累计口径而非单年口径，展示时必须标注 */
    val songRankingIsCumulative: Boolean get() = true
}

object AnnualReportLogic {

    /** 从统计快照派生 [year] 年的报告。 */
    fun build(
        snapshot: ListeningStatsSnapshot,
        year: Int,
        yearStartMs: Long,
        yearEndMs: Long,
        monthStartsMs: List<Long>,
        yearDayStartsMs: List<Long>,
        topSongLimit: Int = 5,
        topArtistLimit: Int = 3,
    ): AnnualReport {
        require(yearEndMs > yearStartMs) { "yearEndMs 必须晚于 yearStartMs" }
        val daysInYear = snapshot.days
            .filter { it.dayStartMs in yearStartMs until yearEndMs }
            .filter { it.listenedMs > 0L || it.playCount > 0 }
            .sortedBy { it.dayStartMs }

        val monthly = MutableList(12) { 0L }
        if (monthStartsMs.size == 12) {
            for (day in daysInYear) {
                val month = monthIndexOf(day.dayStartMs, monthStartsMs, yearEndMs)
                if (month in monthly.indices) monthly[month] += day.listenedMs
            }
        }
        val busiestMonth = monthly.indices
            .maxByOrNull { monthly[it] }
            ?.takeIf { monthly[it] > 0L } ?: -1

        // 榜单：只收该年内听过的歌，次数是累计口径（见类注释）
        val heardInYear = snapshot.songs.filter {
            it.playCount > 0 && it.lastPlayedAt in yearStartMs until yearEndMs
        }
        val heardSnapshot = ListeningStatsSnapshot(songs = heardInYear)

        return AnnualReport(
            year = year,
            listenedMs = daysInYear.sumOf { it.listenedMs },
            playCount = daysInYear.sumOf { it.playCount },
            activeDays = daysInYear.size,
            longestStreakDays = longestStreak(daysInYear, yearDayStartsMs),
            monthlyListenedMs = monthly,
            busiestMonthIndex = busiestMonth,
            busiestDay = daysInYear.maxByOrNull { it.listenedMs },
            firstActiveDayStartMs = daysInYear.firstOrNull()?.dayStartMs,
            topSongs = ListeningStatsLogic.topSongs(heardSnapshot, topSongLimit),
            topArtists = ListeningStatsLogic.topArtists(heardSnapshot, topArtistLimit),
            distinctSongsHeard = heardInYear.size,
        )
    }

    /** 快照里逐日记录覆盖到的年份（降序），供 UI 给年份选择；无记录返回空 */
    fun availableYears(
        snapshot: ListeningStatsSnapshot,
        yearOfDayStartMs: (Long) -> Int,
    ): List<Int> = snapshot.days
        .filter { it.listenedMs > 0L || it.playCount > 0 }
        .map { yearOfDayStartMs(it.dayStartMs) }
        .distinct()
        .sortedDescending()

    private fun monthIndexOf(
        dayStartMs: Long,
        monthStartsMs: List<Long>,
        yearEndMs: Long,
    ): Int {
        for (index in monthStartsMs.indices) {
            val start = monthStartsMs[index]
            val end = monthStartsMs.getOrNull(index + 1) ?: yearEndMs
            if (dayStartMs in start until end) return index
        }
        return -1
    }

    /** 最长连续收听天数。连续的判定走调用方给的日界序列下标相邻，不用固定 86400000ms 推算（夏令时日长不
     * 是 24 小时）。日界序列为空时无法判定连续，退化为「有记录记 1 天」。 */
    private fun longestStreak(
        daysInYear: List<DayPlayStat>,
        yearDayStartsMs: List<Long>,
    ): Int {
        if (daysInYear.isEmpty()) return 0
        if (yearDayStartsMs.isEmpty()) return 1
        val indexByDayStart = HashMap<Long, Int>(yearDayStartsMs.size)
        yearDayStartsMs.forEachIndexed { index, start -> indexByDayStart[start] = index }
        val activeIndices = daysInYear
            .mapNotNull { indexByDayStart[it.dayStartMs] }
            .sorted()
        if (activeIndices.isEmpty()) return 1
        var longest = 1
        var current = 1
        for (i in 1 until activeIndices.size) {
            current = if (activeIndices[i] == activeIndices[i - 1] + 1) {
                current + 1
            } else {
                1
            }
            if (current > longest) longest = current
        }
        return longest
    }
}
