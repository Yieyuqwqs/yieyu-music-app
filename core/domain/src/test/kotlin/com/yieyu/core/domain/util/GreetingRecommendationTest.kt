package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.PlayRecord
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPlayStat
import com.yieyu.core.domain.model.UserPlaylist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GreetingRecommendationTest {

    private val now = 20_000L * 86_400_000L + 20 * 3_600_000L
    private val dayMs = 86_400_000L

    private fun song(id: String, title: String, artist: String = "周杰伦") =
        Song(id = id, title = title, artist = artist)

    private fun stat(song: Song, plays: Int, lastPlayedAt: Long = now - dayMs) =
        SongPlayStat(song, playCount = plays, listenedMs = plays * 180_000L, lastPlayedAt = lastPlayedAt)

    private fun pick(
        stats: ListeningStatsSnapshot = ListeningStatsSnapshot(),
        library: LibrarySnapshot = LibrarySnapshot(),
        habits: GreetingHabits = GreetingHabits(),
        period: GreetingPeriod = GreetingPeriod.EVENING,
        epochDay: Long = 20_000L,
        shuffleOffset: Int = 0,
    ) = GreetingRecommendationPicker.pick(
        stats = stats,
        library = library,
        habits = habits,
        period = period,
        epochDay = epochDay,
        shuffleOffset = shuffleOffset,
        nowMs = now,
    )

    @Test
    fun noLocalData_noFabrication() {
        assertNull(pick())
        // 只有空标题/空 id 的脏数据也不编造
        assertNull(
            pick(library = LibrarySnapshot(favorites = listOf(song("", ""), song("1", " ")))),
        )
    }

    @Test
    fun topArtistOtherSong_preferredOverTopSongItself() {
        val top = song("1", "晴天")
        val other = song("2", "稻香")
        val stranger = song("3", "路人歌", artist = "别人")
        val rec = pick(
            stats = ListeningStatsSnapshot(
                songs = listOf(stat(top, 20), stat(other, 2), stat(stranger, 2)),
            ),
            habits = GreetingHabits(
                recentTopArtist = "周杰伦",
                recentTopSongTitle = "晴天",
                recentTopSongPlays = 20,
            ),
        )
        assertEquals("稻香", rec?.song?.title)
        assertEquals(GreetingRecommendationReason.TOP_ARTIST_OTHER, rec?.reason)
        // 队列含选中歌且排第一，点播后顺着听
        assertEquals(rec?.song, rec?.queue?.first())
    }

    @Test
    fun favoriteNeglected_preferred() {
        val neglected = song("1", "收藏的宝藏", artist = "甲")
        val played = song("2", "常听的", artist = "乙")
        val rec = pick(
            stats = ListeningStatsSnapshot(songs = listOf(stat(played, 4))),
            library = LibrarySnapshot(favorites = listOf(neglected)),
        )
        assertEquals("收藏的宝藏", rec?.song?.title)
        assertEquals(GreetingRecommendationReason.FAVORITE_NEGLECTED, rec?.reason)
    }

    @Test
    fun recentArtistOtherSong_recommended() {
        val recent = song("1", "刚听的", artist = "林俊杰")
        val sibling = song("2", "江南", artist = "林俊杰")
        val rec = pick(
            library = LibrarySnapshot(
                recents = listOf(PlayRecord(recent, now - 3_600_000L)),
                playlists = listOf(
                    UserPlaylist(id = "p1", name = "歌单", createdAt = now, songs = listOf(sibling)),
                ),
            ),
        )
        // 刚听的那首不推，推同歌手的另一首
        assertEquals("江南", rec?.song?.title)
        assertEquals(GreetingRecommendationReason.RECENT_ARTIST, rec?.reason)
    }

    @Test
    fun stableSameDayPeriodAndInputOrderIndependent() {
        val songs = (1..8).map { song("$it", "歌$it", artist = "歌手$it") }
        val library = LibrarySnapshot(favorites = songs)
        val a = pick(library = library)
        repeat(10) { assertEquals(a, pick(library = library)) }
        // 输入顺序打乱结果不变（确定性排序）
        val shuffled = LibrarySnapshot(favorites = songs.reversed())
        assertEquals(a?.song, pick(library = shuffled)?.song)
    }

    @Test
    fun shuffleOffset_cyclesCandidates() {
        val songs = (1..6).map { song("$it", "歌$it", artist = "歌手$it") }
        val library = LibrarySnapshot(favorites = songs)
        val first = pick(library = library, shuffleOffset = 0)?.song
        val second = pick(library = library, shuffleOffset = 1)?.song
        assertNotEquals(first, second)
        // 轮完一圈回到第一首
        assertEquals(first, pick(library = library, shuffleOffset = songs.size)?.song)
    }

    @Test
    fun emotionBoundary_sadMoodNeverRecommendsUplifting() {
        val happy = song("1", "快乐派对", artist = "甲")
        val gentle = song("2", "伤感的眼泪", artist = "乙")
        val neutral = song("3", "晴天", artist = "丙")
        val habits = GreetingHabits(recentMood = GreetingMood.SAD)
        // 嗨歌就算收藏了也不推（不强行打气）
        for (offset in 0..5) {
            val rec = pick(
                library = LibrarySnapshot(favorites = listOf(happy, gentle, neutral)),
                habits = habits,
                shuffleOffset = offset,
            )
            assertNotEquals("快乐派对", rec?.song?.title)
        }
        // 只剩嗨歌时宁可不推
        assertNull(
            pick(library = LibrarySnapshot(favorites = listOf(happy)), habits = habits),
        )
        // 文案递纸巾不调侃
        val rec = pick(
            library = LibrarySnapshot(favorites = listOf(gentle)),
            habits = habits,
        )!!
        val line = GreetingRecommendationPicker.line(
            rec, GreetingMood.SAD, GreetingPeriod.LATE_NIGHT, english = false,
        )
        assertTrue(line.contains("陪你听"))
        assertTrue(!line.contains("小珍珠") && !line.contains("想起谁"))
    }

    @Test
    fun emotionBoundary_lateNightUpliftingNeverRecommendsSad() {
        val sad = song("1", "分手之后", artist = "甲")
        val lively = song("2", "阳光舞曲", artist = "乙")
        val habits = GreetingHabits(recentMood = GreetingMood.UPLIFTING)
        for (offset in 0..5) {
            val rec = pick(
                library = LibrarySnapshot(favorites = listOf(sad, lively)),
                habits = habits,
                period = GreetingPeriod.LATE_NIGHT,
                shuffleOffset = offset,
            )
            assertEquals("阳光舞曲", rec?.song?.title)
        }
        // 只剩悲伤歌时深夜嗨不推（不泼冷水）；白天则可以推
        assertNull(
            pick(
                library = LibrarySnapshot(favorites = listOf(sad)),
                habits = habits,
                period = GreetingPeriod.LATE_NIGHT,
            ),
        )
        assertEquals(
            "分手之后",
            pick(
                library = LibrarySnapshot(favorites = listOf(sad)),
                habits = habits,
                period = GreetingPeriod.AFTERNOON,
            )?.song?.title,
        )
        // 深夜嗨文案带劲不丧
        val rec = pick(
            library = LibrarySnapshot(favorites = listOf(lively)),
            habits = habits,
            period = GreetingPeriod.LATE_NIGHT,
        )!!
        val line = GreetingRecommendationPicker.line(
            rec, GreetingMood.UPLIFTING, GreetingPeriod.LATE_NIGHT, english = false,
        )
        assertTrue(line.contains("带劲"))
    }

    @Test
    fun line_defaultInvitationWithArtist() {
        val rec = pick(library = LibrarySnapshot(favorites = listOf(song("1", "晴天"))))!!
        val line = GreetingRecommendationPicker.line(
            rec, GreetingMood.UNKNOWN, GreetingPeriod.EVENING, english = false,
        )
        assertEquals("试试《晴天》？ · 周杰伦", line)
    }
}
