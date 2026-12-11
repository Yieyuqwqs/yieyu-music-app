package com.yieyu.core.domain.model

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 歌曲故事分享卡的数据组装（纯逻辑，绘图在 feature 层复用海报设施）。
 *
 * 内容全部来自真实数据：本地听歌统计（播放次数/累计时长/最近一次）、
 * 当前歌词里选出的一句、用户在这首歌上记的笔记数。
 * 没听过（统计里没有）就如实空态——卡片只放封面歌名并标注
 * 「还没留下收听记录」，绝不编造次数。
 */
data class SongStory(
    val song: Song,
    /** 代表歌词句；无歌词或全是制作信息行时为 null */
    val lyricLine: String?,
    /** 有效播放次数；0 = 统计里没有这首 */
    val playCount: Int,
    /** 累计收听时长（毫秒） */
    val listenedMs: Long,
    /** 最近一次播放时刻；0 = 无记录 */
    val lastPlayedAtMs: Long,
    /** 在全部歌曲中的收听时长排名（1 起）；无记录为 null */
    val rankByListened: Int?,
    /** 用户在这首歌上的时间戳笔记数 */
    val noteCount: Int,
) {
    val hasListeningData: Boolean get() = playCount > 0 || listenedMs > 0L

    /** 数据行文案（卡片逐行画）；无数据时只有一句如实说明 */
    fun dataLines(): List<String> {
        if (!hasListeningData) {
            return listOf("还没留下收听记录", "听完这首，故事就开始了")
        }
        return buildList {
            add("听过 $playCount 次 · 累计 ${formatListened(listenedMs)}")
            rankByListened?.let { add("在你的歌单里排第 $it 位") }
            if (lastPlayedAtMs > 0L) {
                add("最近一次 ${formatDate(lastPlayedAtMs)}")
            }
            if (noteCount > 0) {
                add("在这首歌上留了 $noteCount 条笔记")
            }
        }
    }

    companion object {
        fun formatListened(listenedMs: Long): String {
            val totalMinutes = listenedMs / 60_000L
            return when {
                listenedMs < 60_000L -> "${(listenedMs / 1000L).coerceAtLeast(1L)} 秒"
                totalMinutes < 60L -> "$totalMinutes 分钟"
                else -> {
                    val hours = totalMinutes / 60L
                    val minutes = totalMinutes % 60L
                    if (minutes == 0L) "$hours 小时" else "$hours 小时 $minutes 分钟"
                }
            }
        }

        fun formatDate(epochMs: Long): String =
            SimpleDateFormat("yyyy 年 M 月 d 日", Locale.CHINA).format(Date(epochMs))
    }
}

object SongStoryLogic {

    /** 制作信息行特征：选代表句时跳过（作词/作曲/编曲等不是歌词本身） */
    private val CREDIT_PREFIXES = listOf(
        "作词", "作曲", "编曲", "制作", "演唱", "原唱", "词：", "曲：", "词:", "曲:",
        "lyrics", "music", "composed", "arranged", "produced",
    )

    fun build(
        song: Song,
        lyric: Lyric,
        stats: ListeningStatsSnapshot,
        noteCount: Int,
    ): SongStory {
        val stat = stats.songs.firstOrNull {
            it.song.source == song.source && it.song.id == song.id
        }
        val rank = stat?.takeIf { it.listenedMs > 0L }?.let { mine ->
            stats.songs.count { it.listenedMs > mine.listenedMs } + 1
        }
        return SongStory(
            song = song,
            lyricLine = pickLyricLine(lyric),
            playCount = stat?.playCount ?: 0,
            listenedMs = stat?.listenedMs ?: 0L,
            lastPlayedAtMs = stat?.lastPlayedAt ?: 0L,
            rankByListened = rank,
            noteCount = noteCount.coerceAtLeast(0),
        )
    }

    /**
     * 代表句：跳过制作信息行与过短的语气词行，取中段最长的一行
     * （副歌句通常更长更完整）；全都不合格时退回第一行非空歌词，
     * 一行都没有返回 null。
     */
    fun pickLyricLine(lyric: Lyric): String? {
        val candidates = lyric.lines
            .map { it.text.trim() }
            .filter { it.isNotEmpty() && !isCreditLine(it) }
        if (candidates.isEmpty()) return null
        val substantial = candidates.filter { it.length >= MIN_LINE_LENGTH }
        if (substantial.isEmpty()) return candidates.first()
        // 中段优先：掐头去尾各 1/6，避开前奏念白与结尾重复淡出
        val head = substantial.size / 6
        val middle = substantial.subList(head, substantial.size - head)
            .ifEmpty { substantial }
        return middle.maxByOrNull { it.length }
    }

    fun isCreditLine(text: String): Boolean {
        val lower = text.lowercase()
        return CREDIT_PREFIXES.any { lower.startsWith(it) }
    }

    private const val MIN_LINE_LENGTH = 6
}
