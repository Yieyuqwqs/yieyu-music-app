package com.yieyu.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PodcastTest {

    private fun entry(
        progressMs: Long = 0L,
        durationMs: Long = 3_600_000L,
        finished: Boolean = false,
    ) = PodcastEntry(
        songId = "local:content://x/1",
        title = "第 1 集",
        durationMs = durationMs,
        progressMs = progressMs,
        finished = finished,
    )

    @Test
    fun resume_deepProgressResumes() {
        assertEquals(1_800_000L, PodcastLogic.resumePositionMs(entry(1_800_000L)))
    }

    @Test
    fun resume_shallowOrFinishedStartsOver() {
        assertNull(PodcastLogic.resumePositionMs(entry(3_000L)))
        assertNull(PodcastLogic.resumePositionMs(entry(1_800_000L, finished = true)))
        assertNull(PodcastLogic.resumePositionMs(null))
    }

    @Test
    fun resume_nearEndStartsOver() {
        // 距结尾 5 秒：续播到片尾没意义，从头
        assertNull(PodcastLogic.resumePositionMs(entry(3_595_000L)))
        assertTrue(PodcastLogic.isFinishedAt(3_595_000L, 3_600_000L))
    }

    @Test
    fun resume_unknownDurationStillResumes() {
        assertEquals(
            600_000L,
            PodcastLogic.resumePositionMs(entry(600_000L, durationMs = 0L)),
        )
    }

    @Test
    fun bookmarks_dedupeNearSamePositionAndSort() {
        var bookmarks = emptyList<PodcastBookmark>()
        bookmarks = PodcastLogic.addBookmark(bookmarks, PodcastBookmark(60_000L, "重点"))
        bookmarks = PodcastLogic.addBookmark(bookmarks, PodcastBookmark(60_500L, "连点"))
        bookmarks = PodcastLogic.addBookmark(bookmarks, PodcastBookmark(10_000L))
        assertEquals(2, bookmarks.size)
        assertEquals(10_000L, bookmarks[0].positionMs)
        assertEquals("重点", bookmarks[1].note)
    }

    @Test
    fun chapters_mergeEmbeddedWinsOnSamePoint() {
        val embedded = listOf(PodcastChapter(0L, "开场", embedded = true))
        val manual = listOf(
            PodcastChapter(500L, "手动同点"),
            PodcastChapter(120_000L, "第二章"),
        )
        val merged = PodcastLogic.mergeChapters(embedded, manual)
        assertEquals(2, merged.size)
        assertEquals("开场", merged[0].title)
        assertTrue(merged[0].embedded)
    }

    @Test
    fun chapterNavigation_previousAndNext() {
        val chapters = listOf(
            PodcastChapter(0L, "一"),
            PodcastChapter(100_000L, "二"),
            PodcastChapter(200_000L, "三"),
        )
        assertEquals(1, PodcastLogic.chapterIndexAt(chapters, 150_000L))
        assertEquals(-1, PodcastLogic.chapterIndexAt(chapters, -1L))
        // 本章播了 50 秒：上一章先回本章开头
        assertEquals(100_000L, PodcastLogic.previousChapterTargetMs(chapters, 150_000L))
        // 本章刚开始 2 秒：去上一章
        assertEquals(0L, PodcastLogic.previousChapterTargetMs(chapters, 102_000L))
        assertEquals(200_000L, PodcastLogic.nextChapterTargetMs(chapters, 150_000L))
        assertNull(PodcastLogic.nextChapterTargetMs(chapters, 250_000L))
    }

    @Test
    fun codec_roundTripWithSpecialChars() {
        val original = listOf(
            PodcastEntry(
                songId = "local:content://a/b?x=1;2,3",
                title = "标题\t带\n特殊;字符,和%号",
                artist = "主播",
                durationMs = 3_600_000L,
                progressMs = 123_456L,
                finished = false,
                updatedAtMs = 999L,
                bookmarks = listOf(PodcastBookmark(60_000L, "备注;含,分隔符", 111L)),
                chapters = listOf(PodcastChapter(0L, "开场", embedded = false)),
            ),
        )
        val decoded = PodcastEntryCodec.decode(PodcastEntryCodec.encode(original))
        assertEquals(original, decoded)
    }

    @Test
    fun codec_badLinesSkippedNotWholeTable() {
        val good = PodcastEntryCodec.encode(listOf(entry(60_000L)))
        val decoded = PodcastEntryCodec.decode("坏行没有字段\n$good\n\t\t")
        assertEquals(1, decoded.size)
        assertEquals(60_000L, decoded[0].progressMs)
        assertTrue(PodcastEntryCodec.decode(null).isEmpty())
        assertTrue(PodcastEntryCodec.decode("").isEmpty())
    }

    @Test
    fun prune_keepsMostRecent() {
        val entries = (0 until PodcastLogic.MAX_ENTRIES + 10).map { i ->
            entry().copy(songId = "local:$i", updatedAtMs = i.toLong())
        }
        val pruned = PodcastLogic.pruneEntries(entries)
        assertEquals(PodcastLogic.MAX_ENTRIES, pruned.size)
        assertEquals(PodcastLogic.MAX_ENTRIES + 9L, pruned.first().updatedAtMs)
    }

    // ---- ID3 CHAP ----

    private fun id3WithChapters(): ByteArray {
        fun frame(id: String, payload: ByteArray): ByteArray {
            val header = ByteArray(10)
            id.forEachIndexed { i, c -> header[i] = c.code.toByte() }
            // v2.3 帧大小是普通 u32
            header[4] = (payload.size ushr 24).toByte()
            header[5] = (payload.size ushr 16).toByte()
            header[6] = (payload.size ushr 8).toByte()
            header[7] = payload.size.toByte()
            return header + payload
        }
        fun u32(value: Int) = byteArrayOf(
            (value ushr 24).toByte(), (value ushr 16).toByte(),
            (value ushr 8).toByte(), value.toByte(),
        )
        fun chap(elementId: String, startMs: Int, title: String): ByteArray {
            val tit2 = frame(
                "TIT2",
                byteArrayOf(3) + title.encodeToByteArray(),
            )
            val payload = elementId.encodeToByteArray() + byteArrayOf(0) +
                u32(startMs) + u32(startMs + 60_000) + u32(0xFFFF_FFFF.toInt()) +
                u32(0xFFFF_FFFF.toInt()) + tit2
            return frame("CHAP", payload)
        }
        val frames = chap("ch1", 0, "开场白") + chap("ch2", 125_000, "正题")
        val header = ByteArray(10)
        header[0] = 'I'.code.toByte()
        header[1] = 'D'.code.toByte()
        header[2] = '3'.code.toByte()
        header[3] = 3 // v2.3
        // synchsafe 标签大小
        header[6] = ((frames.size ushr 21) and 0x7F).toByte()
        header[7] = ((frames.size ushr 14) and 0x7F).toByte()
        header[8] = ((frames.size ushr 7) and 0x7F).toByte()
        header[9] = (frames.size and 0x7F).toByte()
        return header + frames + ByteArray(100) // 后面是音频数据，不该被当帧解析
    }

    @Test
    fun id3Chapters_parsedWithTitles() {
        val chapters = Id3ChapterParser.parse(id3WithChapters())
        assertEquals(2, chapters.size)
        assertEquals(0L, chapters[0].startMs)
        assertEquals("开场白", chapters[0].title)
        assertEquals(125_000L, chapters[1].startMs)
        assertEquals("正题", chapters[1].title)
        assertTrue(chapters.all { it.embedded })
    }

    @Test
    fun id3Chapters_nonId3ReturnsEmpty() {
        assertTrue(Id3ChapterParser.parse(ByteArray(0)).isEmpty())
        assertTrue(Id3ChapterParser.parse("fLaC....".encodeToByteArray()).isEmpty())
        assertTrue(Id3ChapterParser.parse(ByteArray(64) { 0xFF.toByte() }).isEmpty())
    }
}
