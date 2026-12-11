package com.yieyu.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ListeningDiaryTest {

    private val day = 1_700_000_000_000L
    private val nextDay = day + 86_400_000L

    @Test
    fun summarize_usesDayStatsAndRecentsTop() {
        val songA = Song(id = "a", title = "甲", artist = "歌手甲")
        val songB = Song(id = "b", title = "乙", artist = "歌手乙")
        val stats = ListeningStatsSnapshot(
            days = listOf(DayPlayStat(day, listenedMs = 3_600_000L, playCount = 12)),
        )
        val recents = listOf(
            PlayRecord(songA, day + 1000),
            PlayRecord(songA, day + 2000),
            PlayRecord(songB, day + 3000),
            PlayRecord(songB, nextDay + 1000),
        )
        val entry = ListeningDiaryLogic.summarize(day, nextDay, stats, recents)
        assertEquals(3_600_000L, entry.listenedMs)
        assertEquals(12, entry.playCount)
        assertEquals("甲", entry.topSongTitle)
    }

    @Test
    fun summarize_noData_honestZeros() {
        val entry = ListeningDiaryLogic.summarize(
            day, nextDay, ListeningStatsSnapshot(), emptyList(),
        )
        assertEquals(0L, entry.listenedMs)
        assertEquals(0, entry.playCount)
        assertNull(entry.topSongTitle)
    }

    @Test
    fun upsert_sameDayOverwrites_andTrimsNote() {
        val first = DiaryEntry(dayStartMs = day, moodNote = "第一句")
        val second = DiaryEntry(
            dayStartMs = day,
            moodNote = "  " + "长".repeat(200) + "  ",
        )
        val entries = ListeningDiaryLogic.upsert(listOf(first), second)
        assertEquals(1, entries.size)
        assertEquals(ListeningDiaryLogic.MAX_NOTE_LENGTH, entries[0].moodNote.length)
    }

    @Test
    fun codec_roundTripWithSpecialChars() {
        val entries = listOf(
            DiaryEntry(
                dayStartMs = day,
                moodNote = "今天\t有点\n累\\但歌很好",
                listenedMs = 123_000L,
                playCount = 5,
                topSongTitle = "歌\t名",
                topSongArtist = "歌手",
                updatedAtMs = day + 999,
            ),
            DiaryEntry(dayStartMs = day - 86_400_000L, moodNote = ""),
        )
        val decoded = ListeningDiaryCodec.decode(ListeningDiaryCodec.encode(entries))
        assertEquals(entries, decoded)
    }

    @Test
    fun codec_dirtyInput_skipsBadLines() {
        assertTrue(ListeningDiaryCodec.decode(null).isEmpty())
        assertTrue(ListeningDiaryCodec.decode("garbage\n1\t2").isEmpty())
    }

    @Test
    fun promptFor_gentleVariants() {
        assertTrue(ListeningDiaryLogic.promptFor(0L, 0).contains("不写也没关系"))
        assertTrue(
            ListeningDiaryLogic.promptFor(3 * 60 * 60 * 1000L, 30)
                .contains("待了挺久"),
        )
    }
}
