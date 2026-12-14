package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.Song

/** 问候推荐的理由（界面文案与测试都以它为准，不靠猜） */
enum class GreetingRecommendationReason {
    /** 常听歌手的其他歌（不是听得最多的那首本身） */
    TOP_ARTIST_OTHER,

    /** 收藏了但没怎么听的 */
    FAVORITE_NEGLECTED,

    /** 最近听过的同歌手其他歌 */
    RECENT_ARTIST,

    /** 与当前时段/情绪合拍的本地库歌曲 */
    MOOD_MATCH,

    /** 从用户自己的歌单/收藏里挑的（无更具体理由时） */
    LIBRARY_PICK,
}

/** 问候区带的一首推荐歌。[song] 是本地真实数据里的歌（统计/收藏/最近/歌单快照），绝不编造歌名；
 * [queue] 是同批候选排好的播放队列（含 [song]），点播后能顺着听。 */
data class GreetingRecommendation(
    val song: Song,
    val reason: GreetingRecommendationReason,
    val queue: List<Song>,
)

/** 问候推荐选歌：纯函数、零联网，只用本地真实数据。候选池 = 听歌统计 + 收藏 + 最近播放 + 自建歌单里
 * 的歌（按平台+id 去重）。 */
object GreetingRecommendationPicker {

    private const val RECENT_EXCLUDE_MS = 2L * 60 * 60 * 1000
    private const val RECENT_ARTIST_WINDOW_MS = 7L * 24 * 60 * 60 * 1000
    private const val MAX_QUEUE = 20
    private const val SHUFFLE_POOL = 12

    fun pick(
        stats: ListeningStatsSnapshot,
        library: LibrarySnapshot,
        habits: GreetingHabits,
        period: GreetingPeriod,
        epochDay: Long,
        shuffleOffset: Int = 0,
        nowMs: Long,
    ): GreetingRecommendation? {
        val playCountByKey = HashMap<String, Int>()
        val lastPlayedByKey = HashMap<String, Long>()
        for (stat in stats.songs) {
            val key = keyOf(stat.song)
            playCountByKey[key] = maxOf(playCountByKey[key] ?: 0, stat.playCount)
            lastPlayedByKey[key] = maxOf(lastPlayedByKey[key] ?: 0L, stat.lastPlayedAt)
        }
        for (record in library.recents) {
            val key = keyOf(record.song)
            lastPlayedByKey[key] = maxOf(lastPlayedByKey[key] ?: 0L, record.playedAt)
        }
        val favoriteKeys = library.favorites.mapTo(HashSet()) { keyOf(it) }
        val playlistKeys = HashSet<String>()
        for (playlist in library.playlists) {
            for (song in playlist.songs) playlistKeys += keyOf(song)
        }
        val recentArtists = library.recents
            .filter { it.playedAt >= nowMs - RECENT_ARTIST_WINDOW_MS }
            .flatMap { artistNames(it.song) }
            .toSet()

        // 候选池去重：统计快照优先（字段最新），其次收藏/最近/歌单
        val pool = (stats.songs.map { it.song } + library.favorites +
            library.recents.map { it.song } +
            library.playlists.flatMap { it.songs })
            .filter { it.id.isNotBlank() && it.title.isNotBlank() }
            .distinctBy { keyOf(it) }

        val topArtist = habits.recentTopArtist?.takeIf { it.isNotBlank() }
        val topSongTitle = habits.recentTopSongTitle?.takeIf { it.isNotBlank() }

        data class Scored(val song: Song, val score: Int, val reason: GreetingRecommendationReason)

        val scored = pool.mapNotNull { song ->
            val key = keyOf(song)
            val plays = playCountByKey[key] ?: 0
            val lastPlayed = lastPlayedByKey[key] ?: 0L
            val songMood = GreetingHabits.classifyMood(song.title, song.album)

            // 情绪边界硬过滤（过滤空了宁可不推，见文件头）
            when {
                habits.recentMood == GreetingMood.SAD &&
                    songMood == GreetingMood.UPLIFTING -> return@mapNotNull null
                habits.recentMood == GreetingMood.UPLIFTING &&
                    period == GreetingPeriod.LATE_NIGHT &&
                    songMood == GreetingMood.SAD -> return@mapNotNull null
            }
            // 刚听过的不推（池子只剩它时在下面兜底放行）；听得最多的那首本身不推
            val justPlayed = lastPlayed in (nowMs - RECENT_EXCLUDE_MS + 1)..nowMs
            val isTopSong = topSongTitle != null && song.title.trim() == topSongTitle &&
                habits.recentTopSongPlays >= 3 && plays >= habits.recentTopSongPlays

            val artists = artistNames(song)
            // 奖励表：命中的项累分，理由取权重最高的一项（先到先得，同分不覆盖）
            val awards = listOfNotNull(
                (40 to GreetingRecommendationReason.TOP_ARTIST_OTHER)
                    .takeIf { topArtist != null && topArtist in artists && !isTopSong },
                (35 to GreetingRecommendationReason.FAVORITE_NEGLECTED)
                    .takeIf { key in favoriteKeys && plays <= 1 },
                (25 to GreetingRecommendationReason.RECENT_ARTIST)
                    .takeIf { artists.any { it in recentArtists } && !justPlayed },
                (20 to GreetingRecommendationReason.MOOD_MATCH)
                    .takeIf { moodMatches(songMood, habits.recentMood, period) },
            )
            val (awardScore, reason) = awards.fold(
                0 to GreetingRecommendationReason.LIBRARY_PICK,
            ) { (score, current), (points, why) ->
                (score + points) to
                    (why.takeIf { points > (reasonWeights[current] ?: 0) } ?: current)
            }
            var score = awardScore +
                (key in favoriteKeys).asBit() * 10 +
                (key in playlistKeys).asBit() * 5
            // 听过几次说明合口味，但听太多就没新鲜感了
            score += when (plays) {
                0 -> 4
                in 1..2 -> 6
                in 3..5 -> 3
                else -> 0
            }
            score -= (lastPlayed > 0L &&
                nowMs - lastPlayed < 24L * 60 * 60 * 1000).asBit() * 15
            Scored(song, score, reason) to (justPlayed || isTopSong)
        }
        // 优先没刚听过/不是常听榜首的；全被排除时才放行（总比没推荐强）；
        // 池子/候选为空时 eligible 为空，尾部 takeIf 落 null
        val eligible = scored.filterNot { it.second }.map { it.first }
            .ifEmpty { scored.map { it.first } }

        // 确定性排序：分数 + 当日种子抖动（0..12，让近分候选跨天轮换），
        // 末位用歌曲键兜底，输入顺序不影响结果
        val ranked = eligible.sortedWith(
            compareByDescending<Scored> {
                it.score + seededJitter(epochDay, period, keyOf(it.song))
            }.thenBy { keyOf(it.song) },
        )
        return ranked.takeIf { it.isNotEmpty() }?.let { present ->
            val index = Math.floorMod(shuffleOffset, minOf(present.size, SHUFFLE_POOL))
            val chosen = present[index]
            // 队列从选中那首开始顺着排（点播后下一首也是同批推荐）
            val queue = (present.drop(index) + present.take(index))
                .take(MAX_QUEUE)
                .map { it.song }
            GreetingRecommendation(chosen.song, chosen.reason, queue)
        }
    }

    /** 推荐行文案。语气守情绪边界：悲伤时递纸巾不调侃、深夜嗨歌带劲不丧，其余「试试《歌名》？」式邀请。歌名过长截断，
     * 歌手有才带。 */
    fun line(
        recommendation: GreetingRecommendation,
        mood: GreetingMood,
        period: GreetingPeriod,
        english: Boolean,
    ): String {
        val song = recommendation.song
        val shown = song.title.trim().ellipsize(18)
        val artist = song.artist.trim().takeIf { it.isNotEmpty() && it != "未知歌手" }
        val suffix = artist?.let { " · $it" }.orEmpty()
        return when {
            english && mood == GreetingMood.SAD ->
                "How about “$shown”? I'll keep you company$suffix"
            english && mood == GreetingMood.UPLIFTING && period == GreetingPeriod.LATE_NIGHT ->
                "Something lively: “$shown”?$suffix"
            english -> "Try “$shown”?$suffix"
            mood == GreetingMood.SAD -> "陪你听《$shown》？$suffix"
            mood == GreetingMood.UPLIFTING && period == GreetingPeriod.LATE_NIGHT ->
                "来首带劲的《$shown》？$suffix"
            else -> "试试《$shown》？$suffix"
        }
    }

    /** 时段/情绪合拍：悲伤时合拍的是温柔歌，深夜嗨合拍带劲的，清晨偏明亮 */
    private fun moodMatches(
        songMood: GreetingMood,
        recentMood: GreetingMood,
        period: GreetingPeriod,
    ): Boolean = when {
        recentMood == GreetingMood.SAD -> songMood == GreetingMood.SAD
        recentMood == GreetingMood.UPLIFTING -> songMood == GreetingMood.UPLIFTING
        period == GreetingPeriod.LATE_NIGHT -> songMood == GreetingMood.SAD
        period == GreetingPeriod.DAWN || period == GreetingPeriod.MORNING ->
            songMood == GreetingMood.UPLIFTING
        else -> false
    }

    private val reasonWeights = mapOf(
        GreetingRecommendationReason.TOP_ARTIST_OTHER to 40,
        GreetingRecommendationReason.FAVORITE_NEGLECTED to 35,
        GreetingRecommendationReason.RECENT_ARTIST to 25,
        GreetingRecommendationReason.MOOD_MATCH to 20,
        GreetingRecommendationReason.LIBRARY_PICK to 0,
    )

    private fun keyOf(song: Song): String = "${song.source.apiValue}:${song.id}"

    private fun artistNames(song: Song): List<String> = song.artist.split('/')
        .map { it.trim() }
        .filter { it.isNotEmpty() && it != "未知歌手" }
        .distinct()

    /** 0..12 的确定性抖动：同一天同一时段同歌恒定，跨天散开 */
    private fun seededJitter(epochDay: Long, period: GreetingPeriod, key: String): Int {
        var x = epochDay * -7046029254386353131L + period.ordinal * -4658895280553007687L +
            key.hashCode().toLong()
        x = (x xor (x ushr 30)) * -4658895280553007687L
        x = (x xor (x ushr 27)) * -7723592293110705685L
        x = x xor (x ushr 31)
        return Math.floorMod(x, 13L).toInt()
    }
}
