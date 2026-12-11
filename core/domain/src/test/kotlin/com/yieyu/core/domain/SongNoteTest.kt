package com.yieyu.core.domain

import com.yieyu.core.domain.model.SongNote
import com.yieyu.core.domain.model.SongNoteCodec
import com.yieyu.core.domain.model.SongNoteLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SongNoteTest {

    private fun note(
        id: String = "n1",
        songId: String = "s1",
        positionMs: Long = 65_000L,
        text: String = "副歌进来这里",
        updatedAtMs: Long = 100L,
    ) = SongNote(
        id = id,
        sourceName = "NETEASE",
        songId = songId,
        songTitle = "歌",
        songArtist = "歌手",
        positionMs = positionMs,
        text = text,
        createdAtMs = 50L,
        updatedAtMs = updatedAtMs,
    )

    @Test
    fun forSong_filtersAndSortsByPosition() {
        val notes = listOf(
            note(id = "b", positionMs = 90_000L),
            note(id = "a", positionMs = 10_000L),
            note(id = "c", songId = "other", positionMs = 5_000L),
        )
        assertEquals(
            listOf("a", "b"),
            SongNoteLogic.forSong(notes, "NETEASE", "s1").map { it.id },
        )
    }

    @Test
    fun upsert_replacesSameIdAndRejectsBlankText() {
        val base = listOf(note())
        val edited = SongNoteLogic.upsert(base, note(text = "改过", updatedAtMs = 200L))
        assertEquals(1, edited.size)
        assertEquals("改过", edited.single().text)
        // 空文本不落盘，原样返回
        assertEquals(base, SongNoteLogic.upsert(base, note(id = "n2", text = "  ")))
    }

    @Test
    fun upsert_clampsPositionAndText() {
        val result = SongNoteLogic.upsert(
            emptyList(),
            note(positionMs = Long.MAX_VALUE, text = "x".repeat(900)),
        )
        assertEquals(SongNoteLogic.MAX_POSITION_MS, result.single().positionMs)
        assertEquals(SongNoteLogic.MAX_TEXT_LENGTH, result.single().text.length)
    }

    @Test
    fun codec_roundTripsSpecialChars() {
        val notes = listOf(
            note(text = "制表\t换行\n反斜\\杠"),
            note(id = "n2", positionMs = 0L, text = "开头"),
        )
        val decoded = SongNoteCodec.decode(SongNoteCodec.encode(notes))
        assertEquals(notes.map { it.id }.toSet(), decoded.map { it.id }.toSet())
        assertEquals(
            "制表\t换行\n反斜\\杠",
            decoded.first { it.id == "n1" }.text,
        )
    }

    @Test
    fun codec_dropsBrokenLines() {
        val raw = "坏行\n" + SongNoteCodec.encode(listOf(note()))
        assertEquals(1, SongNoteCodec.decode(raw).size)
        assertTrue(SongNoteCodec.decode(null).isEmpty())
        assertTrue(SongNoteCodec.decode("").isEmpty())
    }

    @Test
    fun newId_avoidsCollision() {
        val existing = listOf(note(id = "n1000"))
        assertEquals("n1000-1", SongNoteLogic.newId(1000L, existing))
        assertEquals("n2000", SongNoteLogic.newId(2000L, existing))
    }

    @Test
    fun formatPosition_mmss() {
        assertEquals("0:00", SongNoteLogic.formatPosition(0L))
        assertEquals("1:05", SongNoteLogic.formatPosition(65_000L))
        assertEquals("12:59", SongNoteLogic.formatPosition(779_999L))
    }
}
