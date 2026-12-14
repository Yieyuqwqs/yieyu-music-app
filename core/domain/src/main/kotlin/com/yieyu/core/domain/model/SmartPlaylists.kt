package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform
import kotlin.random.Random

/** 智能歌单的纯生成逻辑：不落盘、不联网，每次打开现算。 */
object SmartPlaylists {

    const val DEFAULT_LIMIT = 50

    private fun keyOf(song: Song): Pair<String, String> = song.source.apiValue to song.id

    /** 收藏 + 全部歌单 + 最近播放的并集（按平台+id 去重，收藏顺序优先） */
    fun pool(snapshot: LibrarySnapshot): List<Song> =
        (snapshot.favorites +
            snapshot.playlists.flatMap { it.songs } +
            snapshot.recents.map { it.song })
            .filter { it.id.isNotBlank() }
            .distinctBy { keyOf(it) }

    /** 最近常听：有统计时按「有效次数 → 收听时长 → 最近」排，只看最近 [windowMs] 内听过的（窗口内为空则放宽到全部，
     * 免得隔了一个月回来看到空列表）；完全没有统计时退回最近播放顺序。 */
    fun recentlyMostPlayed(
        stats: ListeningStatsSnapshot,
        snapshot: LibrarySnapshot,
        nowMs: Long,
        limit: Int = DEFAULT_LIMIT,
        windowMs: Long = 30L * 24 * 60 * 60 * 1000,
    ): List<Song> {
        val counted = stats.songs.filter { it.playCount > 0 }
        return counted.takeIf { it.isNotEmpty() }?.let { present ->
            present.filter { nowMs - it.lastPlayedAt <= windowMs }
                .ifEmpty { present }
                .sortedWith(
                    compareByDescending<SongPlayStat> { it.playCount }
                        .thenByDescending { it.listenedMs }
                        .thenByDescending { it.lastPlayedAt },
                )
                .take(limit.coerceAtLeast(0))
                .map { it.song }
        } ?: snapshot.recents.map { it.song }
            .distinctBy { keyOf(it) }
            .take(limit.coerceAtLeast(0))
    }

    /** 随机漫游：从并集池里洗牌抽 [limit] 首。[random] 可注入以便单测。 */
    fun randomRoam(
        snapshot: LibrarySnapshot,
        limit: Int = DEFAULT_LIMIT,
        random: Random = Random.Default,
    ): List<Song> = pool(snapshot).shuffled(random).take(limit.coerceAtLeast(0))

    /** 收藏 + 歌单里属于 [platform] 的歌（最近播放不算「我的收藏」，不进这个筛选） */
    fun byPlatform(snapshot: LibrarySnapshot, platform: MusicPlatform): List<Song> =
        (snapshot.favorites + snapshot.playlists.flatMap { it.songs })
            .filter { it.source == platform && it.id.isNotBlank() }
            .distinctBy { keyOf(it) }

    /** 收藏 + 歌单里各平台的歌曲数（只列有歌的平台，UI 据此出筛选入口） */
    fun platformCounts(snapshot: LibrarySnapshot): Map<MusicPlatform, Int> =
        MusicPlatform.entries.mapNotNull { platform ->
            val count = byPlatform(snapshot, platform).size
            (platform to count).takeIf { count > 0 }
        }.toMap()
}
