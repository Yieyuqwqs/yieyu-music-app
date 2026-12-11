package com.yieyu.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeMachineTest {

    private fun song(id: String, year: Int?) =
        Song(id = id, title = "歌$id", artist = "歌手", releaseYear = year)

    @Test
    fun groupByDecade_newestFirst_unknownLast() {
        val pool = listOf(
            song("a", 1994), song("b", 2023), song("c", null),
            song("d", 1999), song("e", 2008),
        )
        val result = TimeMachine.groupByDecade(pool)
        assertEquals(listOf(2020, 2000, 1990, null), result.groups.map { it.decade })
        assertEquals(4, result.knownCount)
        assertEquals(1, result.unknownCount)
        assertEquals(5, result.poolCount)
        val nineties = result.groups.first { it.decade == 1990 }
        assertEquals("90 年代", nineties.label)
        assertEquals(listOf("d", "a"), nineties.songs.map { it.id })
        assertEquals(1994..1999, nineties.yearSpan)
    }

    @Test
    fun groupByDecade_dirtyYearTreatedUnknown() {
        val result = TimeMachine.groupByDecade(
            listOf(song("a", 0), song("b", 99999), song("c", 1800)),
        )
        assertEquals(0, result.knownCount)
        assertEquals(3, result.unknownCount)
        assertEquals(1, result.groups.size)
        assertNull(result.groups[0].decade)
    }

    @Test
    fun decadeLabel_formats() {
        assertEquals("80 年代", TimeMachine.decadeLabel(1980))
        assertEquals("2000 年代", TimeMachine.decadeLabel(2000))
        assertEquals("2020 年代", TimeMachine.decadeLabel(2020))
    }

    @Test
    fun yearCounts_andSongsOfYear() {
        val pool = listOf(song("a", 2020), song("b", 2020), song("c", 2019))
        assertEquals(listOf(2020 to 2, 2019 to 1), TimeMachine.yearCounts(pool))
        assertEquals(2, TimeMachine.songsOfYear(pool, 2020).size)
        assertTrue(TimeMachine.songsOfYear(pool, 0).isEmpty())
    }

    @Test
    fun parseYearTag_variants() {
        assertEquals(1994, TimeMachine.parseYearTag("1994"))
        assertEquals(1994, TimeMachine.parseYearTag("1994-05-01"))
        assertEquals(1994, TimeMachine.parseYearTag(" 1994/05 "))
        assertNull(TimeMachine.parseYearTag("19945"))
        assertNull(TimeMachine.parseYearTag("未知"))
        assertNull(TimeMachine.parseYearTag(""))
        assertNull(TimeMachine.parseYearTag(null))
        assertNull(TimeMachine.parseYearTag("1800"))
    }
}
