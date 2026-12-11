package com.yieyu.core.domain

import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPlayStat
import com.yieyu.core.domain.model.SongStory
import com.yieyu.core.domain.model.SongStoryLogic
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SongStoryTest {

    private val song = Song(id = "1", title = "歌", artist = "歌手", source = MusicPlatform.NETEASE)

    private fun lyricOf(vararg texts: String) =
        Lyric(texts.mapIndexed { i, t -> LyricLine(i * 3000L, t) })

    @Test
    fun build_withStats_rankAndLines() {
        val other = Song(id = "2", title = "另一首", artist = "x", source = MusicPlatform.NETEASE)
        val stats = ListeningStatsSnapshot(
            songs = listOf(
                SongPlayStat(song = other, playCount = 9, listenedMs = 900_000L),
                SongPlayStat(song = song, playCount = 3, listenedMs = 600_000L, lastPlayedAt = 1_700_000_000_000L),
            ),
        )
        val story = SongStoryLogic.build(song, lyricOf("作词：某人", "这是副歌里最长的一句歌词啊"), stats, noteCount = 2)
        assertTrue(story.hasListeningData)
        assertEquals(3, story.playCount)
        assertEquals(2, story.rankByListened)
        assertEquals("这是副歌里最长的一句歌词啊", story.lyricLine)
        assertTrue(story.dataLines().any { it.contains("听过 3 次") })
        assertTrue(story.dataLines().any { it.contains("2 条笔记") })
    }

    @Test
    fun build_noStats_honestEmptyState() {
        val story = SongStoryLogic.build(song, lyricOf("一句歌词在这里"), ListeningStatsSnapshot(), noteCount = 0)
        assertFalse(story.hasListeningData)
        assertNull(story.rankByListened)
        assertTrue(story.dataLines().first().contains("还没留下收听记录"))
    }

    @Test
    fun pickLyricLine_skipsCreditsAndShortLines() {
        val lyric = lyricOf("作曲：某人", "啦", "真正的一句歌词在这里唱", "编曲：某人")
        assertEquals("真正的一句歌词在这里唱", SongStoryLogic.pickLyricLine(lyric))
        assertNull(SongStoryLogic.pickLyricLine(Lyric()))
        assertNull(SongStoryLogic.pickLyricLine(lyricOf("作词：只有制作信息")))
    }

    @Test
    fun formatListened_units() {
        assertEquals("45 秒", SongStory.formatListened(45_000L))
        assertEquals("10 分钟", SongStory.formatListened(600_000L))
        assertEquals("2 小时", SongStory.formatListened(7_200_000L))
        assertEquals("1 小时 30 分钟", SongStory.formatListened(5_400_000L))
    }
}
