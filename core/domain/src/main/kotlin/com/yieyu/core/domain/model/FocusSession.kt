package com.yieyu.core.domain.model

/** 番茄专注的陪伴声音：歌单 / 本地合成噪声 / 不动当前播放 */
enum class FocusSoundMode(val label: String) {
    PLAYLIST("专注歌单"),
    WHITE_NOISE("白噪音"),
    PINK_NOISE("粉噪音"),
    BROWN_NOISE("棕噪音"),
    KEEP_CURRENT("保持当前播放"),
}

/** 一次专注的结算记录（本地落盘，统计由此派生） */
data class FocusRecord(
    /** 本地时区当天 00:00，由调用方算好传入（同听歌统计口径） */
    val dayStartMs: Long,
    val plannedMinutes: Int,
    /** 实际专注时长（暂停不计） */
    val focusedMs: Long,
    /** 是否走满全程（提前结束 = false，时长照记不抹掉） */
    val completed: Boolean,
    val endedAtMs: Long,
)

/** 专注统计汇总（由 [FocusRecord] 列表派生，不单独落盘） */
data class FocusStats(
    val totalSessions: Int = 0,
    val completedSessions: Int = 0,
    val totalFocusedMs: Long = 0L,
    val todayFocusedMs: Long = 0L,
    val weekFocusedMs: Long = 0L,
    /** 连续专注天数（今天还没专注时从昨天起算，不清零吓人） */
    val streakDays: Int = 0,
)

/**
 * 番茄专注的纯逻辑：时长档位、剩余/进度、统计、记录编解码。
 * 计时与出声在 app 层控制器，这里只管能单测的账。
 */
object FocusLogic {

    /** 提供的专注时长档位（分钟） */
    val DURATIONS_MINUTES: List<Int> = listOf(25, 45)

    /** 记录保留上限（约一年多每天一次，超出淘汰最旧） */
    const val MAX_RECORDS = 600

    /** 计入「专注日」的最低实际时长：开 10 秒就关不算一天 */
    const val STREAK_MIN_MS = 5 * 60_000L

    fun remainingMs(endAtMs: Long, nowMs: Long): Long =
        (endAtMs - nowMs).coerceAtLeast(0L)

    /** 0..1 进度；总时长非法时回 0，不除零 */
    fun progress(elapsedMs: Long, plannedMs: Long): Float {
        if (plannedMs <= 0L) return 0f
        return (elapsedMs.toDouble() / plannedMs).toFloat().coerceIn(0f, 1f)
    }

    /**
     * 汇总统计。[recentDayStarts] 是调用方按本地时区算好的
     * 「今天、昨天、前天…」的 00:00 列表（新→旧），连续天数与
     * 本周（近 7 天）都以它为准，不用固定 86400000ms 推算（夏令时）。
     */
    fun stats(
        records: List<FocusRecord>,
        recentDayStarts: List<Long>,
    ): FocusStats {
        if (records.isEmpty()) return FocusStats()
        val todayStart = recentDayStarts.firstOrNull()
        val weekStarts = recentDayStarts.take(7).toSet()
        val focusedByDay = records.groupBy { it.dayStartMs }
            .mapValues { (_, dayRecords) -> dayRecords.sumOf { it.focusedMs } }

        var streak = 0
        var index = 0
        // 今天还没专注（或没到门槛）时从昨天起算：一天没结束不该断签
        if (todayStart != null &&
            (focusedByDay[todayStart] ?: 0L) < STREAK_MIN_MS
        ) {
            index = 1
        }
        while (index < recentDayStarts.size) {
            val day = recentDayStarts[index]
            if ((focusedByDay[day] ?: 0L) >= STREAK_MIN_MS) {
                streak++
                index++
            } else {
                break
            }
        }

        return FocusStats(
            totalSessions = records.size,
            completedSessions = records.count { it.completed },
            totalFocusedMs = records.sumOf { it.focusedMs },
            todayFocusedMs = todayStart?.let { focusedByDay[it] ?: 0L } ?: 0L,
            weekFocusedMs = records
                .filter { it.dayStartMs in weekStarts }
                .sumOf { it.focusedMs },
            streakDays = streak,
        )
    }

    /** 清洗外部/磁盘记录：钳制数值、按结束时间排序、截断 */
    fun sanitize(records: List<FocusRecord>): List<FocusRecord> =
        records
            .filter { it.dayStartMs > 0L && it.focusedMs > 0L }
            .map {
                it.copy(
                    plannedMinutes = it.plannedMinutes.coerceIn(1, 24 * 60),
                    focusedMs = it.focusedMs.coerceAtMost(24L * 60 * 60 * 1000),
                    endedAtMs = it.endedAtMs.coerceAtLeast(0L),
                )
            }
            .sortedBy { it.endedAtMs }
            .takeLast(MAX_RECORDS)

    /** 记录编解码：一行一条 `day,planned,focused,completed,ended`，坏行跳过 */
    fun encode(records: List<FocusRecord>): String =
        sanitize(records).joinToString("\n") { record ->
            listOf(
                record.dayStartMs.toString(),
                record.plannedMinutes.toString(),
                record.focusedMs.toString(),
                if (record.completed) "1" else "0",
                record.endedAtMs.toString(),
            ).joinToString(",")
        }

    fun decode(text: String?): List<FocusRecord> {
        if (text.isNullOrBlank()) return emptyList()
        val records = text.lineSequence().mapNotNull { line ->
            val parts = line.trim().split(',')
            if (parts.size != 5) return@mapNotNull null
            val day = parts[0].toLongOrNull() ?: return@mapNotNull null
            val planned = parts[1].toIntOrNull() ?: return@mapNotNull null
            val focused = parts[2].toLongOrNull() ?: return@mapNotNull null
            val ended = parts[4].toLongOrNull() ?: return@mapNotNull null
            FocusRecord(
                dayStartMs = day,
                plannedMinutes = planned,
                focusedMs = focused,
                completed = parts[3] == "1",
                endedAtMs = ended,
            )
        }.toList()
        return sanitize(records)
    }
}
