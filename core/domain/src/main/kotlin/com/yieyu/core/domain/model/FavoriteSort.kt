package com.yieyu.core.domain.model

/**
 * 收藏排序方式。字段全部是真数据：
 * - 收藏时间：收藏列表本身「新的在前」（toggle 置顶），顺序即收藏先后；
 *   没有单独的收藏时间戳字段，不编造时间，只用列表顺序表达新旧。
 * - 播放次数：来自听歌统计的有效播放次数（没统计记录 = 0 次，如实排后面）。
 * - 时长：歌曲快照的 durationMs，未知为 0，排在最后。
 */
enum class FavoriteSortMode(val label: String) {
    RECENT_FIRST("收藏时间·新→旧"),
    OLDEST_FIRST("收藏时间·旧→新"),
    TITLE("歌名"),
    ARTIST("歌手"),
    PLAY_COUNT("播放次数"),
    DURATION("时长"),
    ;

    companion object {
        fun fromName(name: String?): FavoriteSortMode =
            entries.firstOrNull { it.name == name } ?: RECENT_FIRST
    }
}

object FavoriteSortLogic {

    /**
     * 按 [mode] 排收藏。[playCountOf] 由调用方接听歌统计，
     * domain 不持有统计快照。所有排序都稳定：同键保持收藏顺序，
     * 列表不会因为重组/刷新无故抖动。
     */
    fun sort(
        favorites: List<Song>,
        mode: FavoriteSortMode,
        playCountOf: (Song) -> Int = { 0 },
    ): List<Song> = when (mode) {
        FavoriteSortMode.RECENT_FIRST -> favorites
        FavoriteSortMode.OLDEST_FIRST -> favorites.reversed()
        FavoriteSortMode.TITLE -> favorites.sortedWith(
            compareBy<Song> { it.title.lowercase() }
                .thenBy { it.artist.lowercase() },
        )
        FavoriteSortMode.ARTIST -> favorites.sortedWith(
            compareBy<Song> { it.artist.lowercase() }
                .thenBy { it.title.lowercase() },
        )
        FavoriteSortMode.PLAY_COUNT -> favorites.sortedByDescending {
            playCountOf(it).coerceAtLeast(0)
        }
        FavoriteSortMode.DURATION -> favorites.sortedByDescending {
            it.durationMs.coerceAtLeast(0L)
        }
    }
}
