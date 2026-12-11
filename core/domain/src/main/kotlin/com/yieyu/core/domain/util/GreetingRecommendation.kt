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

/**
 * 问候区带的一首推荐歌。[song] 是本地真实数据里的歌（统计/收藏/最近/歌单快照），
 * 绝不编造歌名；[queue] 是同批候选排好的播放队列（含 [song]），点播后能顺着听。
 */
data class GreetingRecommendation(
    val song: Song,
    val reason: GreetingRecommendationReason,
    val queue: List<Song>,
)

/**
 * 问候推荐选歌：纯函数、零联网，只用本地真实数据。
 *
 * 候选池 = 听歌统计 + 收藏 + 最近播放 + 自建歌单里的歌（按平台+id 去重）。
 * 打分偏好：常听歌手的其他歌 > 收藏没常听 > 最近同歌手 > 时段/情绪合拍；
 * 刚听过（2 小时内）的直接排除（除非池子里只剩它），听得最多的那首本身
 * 也不推（推荐的意义是「换一首试试」）。同分靠「日期+时段+歌曲」种子抖动
 * 轮换：同一天同一时段恒定、跨天/跨时段自然换，不乱跳。
 * [shuffleOffset] 是用户点「换一首」的次数，在排名前列里确定性轮换。
 *
 * 情绪边界（与问候文案同一套规则，见 HomeGreeting 文件头）：
 * - 常听悲伤歌：不推嗨歌（不强行打气），只推温柔/中性的，文案递纸巾不调侃；
 * - 深夜 + 常听嗨歌：不推悲伤歌，推带劲的，不泼冷水；
 * - 过滤后没候选就返回 null（宁可不推，不越界、不编造）。
 */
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
        val pool = LinkedHashMap<String, Song>()
        fun offer(song: Song) {
            if (song.id.isBlank() || song.title.isBlank()) return
            pool.putIfAbsent(keyOf(song), song)
        }
        stats.songs.forEach { offer(it.song) }
        library.favorites.forEach(::offer)
        library.recents.forEach { offer(it.song) }
        library.playlists.forEach { playlist -> playlist.songs.forEach(::offer) }
        if (pool.isEmpty()) return null

        val topArtist = habits.recentTopArtist?.takeIf { it.isNotBlank() }
        val topSongTitle = habits.recentTopSongTitle?.takeIf { it.isNotBlank() }

        data class Scored(val song: Song, val score: Int, val reason: GreetingRecommendationReason)

        val scored = pool.values.mapNotNull { song ->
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
            var score = 0
            var reason = GreetingRecommendationReason.LIBRARY_PICK
            fun award(points: Int, why: GreetingRecommendationReason) {
                score += points
                // 理由取权重最高的一项（先到先得，同分不覆盖）
                if (points > (reasonWeights[reason] ?: 0)) reason = why
            }
            if (topArtist != null && topArtist in artists && !isTopSong) {
                award(40, GreetingRecommendationReason.TOP_ARTIST_OTHER)
            }
            if (key in favoriteKeys && plays <= 1) {
                award(35, GreetingRecommendationReason.FAVORITE_NEGLECTED)
            }
            if (artists.any { it in recentArtists } && !justPlayed) {
                award(25, GreetingRecommendationReason.RECENT_ARTIST)
            }
            if (moodMatches(songMood, habits.recentMood, period)) {
                award(20, GreetingRecommendationReason.MOOD_MATCH)
            }
            if (key in favoriteKeys) score += 10
            if (key in playlistKeys) score += 5
            // 听过几次说明合口味，但听太多就没新鲜感了
            score += when (plays) {
                0 -> 4
                in 1..2 -> 6
                in 3..5 -> 3
                else -> 0
            }
            if (lastPlayed > 0L && nowMs - lastPlayed < 24L * 60 * 60 * 1000) score -= 15
            Scored(song, score, reason) to (justPlayed || isTopSong)
        }
        if (scored.isEmpty()) return null
        // 优先没刚听过/不是常听榜首的；全被排除时才放行（总比没推荐强）
        val eligible = scored.filterNot { it.second }.map { it.first }
            .ifEmpty { scored.map { it.first } }

        // 确定性排序：分数 + 当日种子抖动（0..12，让近分候选跨天轮换），
        // 末位用歌曲键兜底，输入顺序不影响结果
        val ranked = eligible.sortedWith(
            compareByDescending<Scored> {
                it.score + seededJitter(epochDay, period, keyOf(it.song))
            }.thenBy { keyOf(it.song) },
        )
        val index = Math.floorMod(shuffleOffset, minOf(ranked.size, SHUFFLE_POOL))
        val chosen = ranked[index]
        // 队列从选中那首开始顺着排（点播后下一首也是同批推荐）
        val queue = (ranked.drop(index) + ranked.take(index))
            .take(MAX_QUEUE)
            .map { it.song }
        return GreetingRecommendation(chosen.song, chosen.reason, queue)
    }

    /**
     * 推荐行文案。语气守情绪边界：悲伤时递纸巾不调侃、深夜嗨歌带劲不丧，
     * 其余「试试《歌名》？」式邀请。歌名过长截断，歌手有才带。
     */
    fun line(
        recommendation: GreetingRecommendation,
        mood: GreetingMood,
        period: GreetingPeriod,
        english: Boolean,
    ): String {
        val song = recommendation.song
        val shown = song.title.trim().let { if (it.length > 18) it.take(18) + "…" else it }
        val artist = song.artist.trim().takeIf { it.isNotEmpty() && it != "未知歌手" }
        val suffix = artist?.let { if (english) " · $it" else " · $it" }.orEmpty()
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
