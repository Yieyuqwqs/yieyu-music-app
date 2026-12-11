package com.yieyu.core.domain.model

/**
 * 听歌日记：每天一条——当天听了多久/几首/最常听哪首（自动汇总）
 * + 用户自己写的一句心情。只存本机，不上传。
 *
 * 汇总数在写日记那一刻从听歌统计快照进来（[summarize]），
 * 之后统计被清空也不影响已写的日记；没写过心情的日子不自动生成
 * 条目——日记是用户亲手记的，系统只负责把当天的数备好。
 * 文案边界：提示语温柔、不催、不评判心情好坏。
 */
data class DiaryEntry(
    /** 本地时区当天 00:00 的 epoch 毫秒（与统计 DayPlayStat 同口径） */
    val dayStartMs: Long,
    /** 用户写的一句心情；可空（只记数不写字也是一条日记） */
    val moodNote: String = "",
    /** 写下时当天的收听时长快照 */
    val listenedMs: Long = 0L,
    /** 写下时当天的有效播放次数快照 */
    val playCount: Int = 0,
    /** 当天最常听的一首（标题/歌手快照；没有记录为 null） */
    val topSongTitle: String? = null,
    val topSongArtist: String? = null,
    /** 最后编辑时刻 */
    val updatedAtMs: Long = 0L,
)

object ListeningDiaryLogic {

    const val MAX_ENTRIES = 730
    const val MAX_NOTE_LENGTH = 140

    /**
     * 从统计 + 最近播放汇总某一天。最近播放只有最近 200 条，
     * 「当天最常听」只在那天记录还在窗口内时才有——没有就如实 null，
     * 不拿全时段榜首冒充当天。
     */
    fun summarize(
        dayStartMs: Long,
        nextDayStartMs: Long,
        stats: ListeningStatsSnapshot,
        recents: List<PlayRecord>,
    ): DiaryEntry {
        val day = stats.days.firstOrNull { it.dayStartMs == dayStartMs }
        val todaysRecents = recents.filter { it.playedAt in dayStartMs until nextDayStartMs }
        val top = todaysRecents
            .groupingBy { it.song.source.name to it.song.id }
            .eachCount()
            .maxByOrNull { it.value }
            ?.key
            ?.let { key ->
                todaysRecents.first {
                    (it.song.source.name to it.song.id) == key
                }.song
            }
        return DiaryEntry(
            dayStartMs = dayStartMs,
            listenedMs = day?.listenedMs ?: 0L,
            playCount = day?.playCount ?: 0,
            topSongTitle = top?.title,
            topSongArtist = top?.artist?.takeIf { it.isNotBlank() },
        )
    }

    /** 写入/更新一条：同日覆盖（心情一句，以最后一次为准），按日倒序截断 */
    fun upsert(entries: List<DiaryEntry>, entry: DiaryEntry): List<DiaryEntry> {
        val clean = entry.copy(
            moodNote = entry.moodNote.trim().take(MAX_NOTE_LENGTH),
            listenedMs = entry.listenedMs.coerceAtLeast(0L),
            playCount = entry.playCount.coerceAtLeast(0),
        )
        return (listOf(clean) + entries.filterNot { it.dayStartMs == clean.dayStartMs })
            .sortedByDescending { it.dayStartMs }
            .take(MAX_ENTRIES)
    }

    fun remove(entries: List<DiaryEntry>, dayStartMs: Long): List<DiaryEntry> =
        entries.filterNot { it.dayStartMs == dayStartMs }

    /** 清洗磁盘数据：去重、钳制、截断 */
    fun sanitize(entries: List<DiaryEntry>): List<DiaryEntry> =
        entries
            .filter { it.dayStartMs > 0L }
            .map {
                it.copy(
                    moodNote = it.moodNote.trim().take(MAX_NOTE_LENGTH),
                    listenedMs = it.listenedMs.coerceAtLeast(0L),
                    playCount = it.playCount.coerceAtLeast(0),
                )
            }
            .distinctBy { it.dayStartMs }
            .sortedByDescending { it.dayStartMs }
            .take(MAX_ENTRIES)

    /** 写日记的提示语（按当天听歌量轻轻换一句，不评判、不催促） */
    fun promptFor(listenedMs: Long, playCount: Int): String = when {
        playCount <= 0 && listenedMs <= 0L ->
            "今天还没听歌。想写一句的话，写什么都行，不写也没关系。"
        listenedMs >= 2 * 60 * 60 * 1000L ->
            "今天和音乐待了挺久。留一句话给今天吧。"
        playCount >= 10 ->
            "今天听了不少首。哪一首最像今天？"
        else ->
            "给今天留一句话吧，短短的就好。"
    }
}

/**
 * 日记落盘编解码（纯文本，一行一条，字段以制表符分隔并转义）。
 * 不用 JSON 是为了 domain 零依赖可单测；格式与播放队列编解码同风格。
 */
object ListeningDiaryCodec {

    private const val FIELD = '\t'

    fun encode(entries: List<DiaryEntry>): String =
        entries.joinToString("\n") { e ->
            listOf(
                e.dayStartMs.toString(),
                e.listenedMs.toString(),
                e.playCount.toString(),
                e.updatedAtMs.toString(),
                escape(e.moodNote),
                escape(e.topSongTitle.orEmpty()),
                escape(e.topSongArtist.orEmpty()),
            ).joinToString(FIELD.toString())
        }

    fun decode(raw: String?): List<DiaryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return ListeningDiaryLogic.sanitize(
            raw.lineSequence().mapNotNull { line ->
                val f = line.split(FIELD)
                if (f.size < 4) return@mapNotNull null
                val day = f[0].toLongOrNull()?.takeIf { it > 0L } ?: return@mapNotNull null
                DiaryEntry(
                    dayStartMs = day,
                    listenedMs = f[1].toLongOrNull() ?: 0L,
                    playCount = f[2].toIntOrNull() ?: 0,
                    updatedAtMs = f[3].toLongOrNull() ?: 0L,
                    moodNote = unescape(f.getOrNull(4).orEmpty()),
                    topSongTitle = unescape(f.getOrNull(5).orEmpty()).ifBlank { null },
                    topSongArtist = unescape(f.getOrNull(6).orEmpty()).ifBlank { null },
                )
            }.toList(),
        )
    }

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\t", "\\t")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    private fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    '\\' -> { out.append('\\'); i += 2 }
                    't' -> { out.append('\t'); i += 2 }
                    'n' -> { out.append('\n'); i += 2 }
                    'r' -> { out.append('\r'); i += 2 }
                    else -> { out.append(c); i++ }
                }
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }
}
