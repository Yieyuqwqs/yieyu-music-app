package com.yieyu.core.domain.model

import com.yieyu.core.domain.util.asBit

/** 播客 / 有声书模式的纯逻辑：进度记忆、书签、章节。只对本地文件 / 已下载内容记进度（在线流的「进度」由播放快照管队列，
 * 且直链会过期，播客语义不成立）。 */

/** 书签：某集某时刻的一个标记，可带备注 */
data class PodcastBookmark(
    val positionMs: Long,
    val note: String = "",
    val createdAtMs: Long = 0L,
)

/** 章节：起点 + 标题；[embedded] = 文件内嵌（不可删），false = 手动加的 */
data class PodcastChapter(
    val startMs: Long,
    val title: String,
    val embedded: Boolean = false,
)

/** 一集的播客记录。[songId] 是完整歌曲 id（本地文件为 local:<uri>），标题/歌手/时长随条目存，
 * 资料库「继续听」列表不用再读文件元数据。 */
data class PodcastEntry(
    val songId: String,
    val title: String,
    val artist: String = "",
    val durationMs: Long = 0L,
    /** 上次听到哪（ms）；播完清零并置 [finished] */
    val progressMs: Long = 0L,
    val finished: Boolean = false,
    val updatedAtMs: Long = 0L,
    val bookmarks: List<PodcastBookmark> = emptyList(),
    /** 手动章节（内嵌章节每次播时现读文件，不落盘免得文件换了还显示旧的） */
    val chapters: List<PodcastChapter> = emptyList(),
) {
    /** 听了多少 0..1；时长未知为 0，不编造百分比 */
    val progressFraction: Float
        get() = (progressMs.toFloat() / durationMs.coerceAtLeast(1L))
            .coerceIn(0f, 1f).takeIf { durationMs > 0L } ?: 0f
}

object PodcastLogic {

    /** 进度小于这个数不值得记（刚开头，续播和从头没区别） */
    const val MIN_RESUME_MS = 5_000L

    /** 距结尾小于这个数视为播完：下次从头，不续播到片尾 */
    const val FINISH_TAIL_MS = 10_000L

    /** 书签/章节上限：防误触刷爆存储，也防条目文件无限涨 */
    const val MAX_BOOKMARKS = 200
    const val MAX_CHAPTERS = 500
    const val MAX_ENTRIES = 200

    /** 续播决策：返回应 seek 到的位置，null = 从头播。时长未知（0）时只要进度够深就续——本地文件时长一般读得到，
     * 读不到时续播仍比从头好，ExoPlayer 会钳制越界 seek。 */
    fun resumePositionMs(entry: PodcastEntry?): Long? =
        entry?.takeIf {
            !it.finished && it.progressMs >= MIN_RESUME_MS &&
                !(it.durationMs > 0L &&
                    it.progressMs >= it.durationMs - FINISH_TAIL_MS)
        }?.progressMs

    /** 某位置是否算播完（进度落盘时据此清零 + 标记） */
    fun isFinishedAt(positionMs: Long, durationMs: Long): Boolean =
        durationMs > 0L && positionMs >= durationMs - FINISH_TAIL_MS

    /** 加书签：同位置 ±1s 内已有书签则不重复加（连点防刷）；结果按位置排序 */
    fun addBookmark(
        bookmarks: List<PodcastBookmark>,
        bookmark: PodcastBookmark,
    ): List<PodcastBookmark> =
        (bookmarks + bookmark.copy(note = bookmark.note.trim().take(80)))
            .sortedBy { it.positionMs }
            .takeIf {
                bookmarks.size < MAX_BOOKMARKS && bookmarks.none {
                    kotlin.math.abs(it.positionMs - bookmark.positionMs) < 1_000L
                }
            } ?: bookmarks

    /** 加手动章节：同起点 ±1s 内已有章节（手动或内嵌）则不加，避免列表里两个同点 */
    fun addChapter(
        chapters: List<PodcastChapter>,
        chapter: PodcastChapter,
        embedded: List<PodcastChapter> = emptyList(),
    ): List<PodcastChapter> =
        (chapters + chapter.copy(
            title = chapter.title.trim().take(80).ifBlank { "章节" },
            embedded = false,
        )).sortedBy { it.startMs }
            .takeIf {
                chapters.size < MAX_CHAPTERS && (chapters + embedded).none {
                    kotlin.math.abs(it.startMs - chapter.startMs) < 1_000L
                }
            } ?: chapters

    /** 内嵌 + 手动合并排序（同点去重，内嵌优先——它是文件自带的事实） */
    fun mergeChapters(
        embedded: List<PodcastChapter>,
        manual: List<PodcastChapter>,
    ): List<PodcastChapter> {
        return (embedded + manual).sortedBy { it.startMs }
            .fold(mutableListOf<PodcastChapter>()) { merged, chapter ->
                merged.also {
                    chapter.takeIf {
                        merged.none {
                            kotlin.math.abs(it.startMs - chapter.startMs) < 1_000L
                        }
                    }?.let(merged::add)
                }
            }
    }

    /** 当前所在章节下标；还没到第一章为 -1 */
    fun chapterIndexAt(chapters: List<PodcastChapter>, positionMs: Long): Int =
        chapters.indexOfLast { it.startMs <= positionMs }

    /** 「上一章」目标：本章已播超过 3 秒先回本章开头（播客 App 通例），否则去上一章；没有上一章回 0。 */
    fun previousChapterTargetMs(chapters: List<PodcastChapter>, positionMs: Long): Long {
        val index = chapterIndexAt(chapters, positionMs)
        return chapters.getOrNull(index)?.let { current ->
            current.startMs.takeIf { positionMs - it > 3_000L }
                ?: chapters.getOrNull(index - 1)?.startMs ?: 0L
        } ?: 0L
    }

    /** 「下一章」目标；已在最后一章为 null（按钮禁用，不假装能跳） */
    fun nextChapterTargetMs(chapters: List<PodcastChapter>, positionMs: Long): Long? {
        val index = chapterIndexAt(chapters, positionMs)
        return chapters.getOrNull(index + 1)?.startMs
    }

    /** 条目表修剪：按最近更新保留 [MAX_ENTRIES] 条，旧的淘汰 */
    fun pruneEntries(entries: List<PodcastEntry>): List<PodcastEntry> =
        entries.sortedByDescending { it.updatedAtMs }.take(MAX_ENTRIES)
}

/** 条目表 ↔ 单串文本的编解码（SharedPreferences 一键存整表）。 */
object PodcastEntryCodec {

    fun encode(entries: List<PodcastEntry>): String =
        entries.joinToString("\n") { entry ->
            listOf(
                escape(entry.songId),
                escape(entry.title),
                escape(entry.artist),
                entry.durationMs.toString(),
                entry.progressMs.toString(),
                entry.finished.asBit().toString(),
                entry.updatedAtMs.toString(),
                entry.bookmarks.joinToString(";") { bookmark ->
                    "${bookmark.positionMs},${bookmark.createdAtMs},${escape(bookmark.note)}"
                },
                entry.chapters.joinToString(";") { chapter ->
                    "${chapter.startMs},${escape(chapter.title)}"
                },
            ).joinToString("\t")
        }

    fun decode(raw: String?): List<PodcastEntry> =
        raw.orEmpty().split('\n').mapNotNull { line ->
            line.split('\t').takeIf { it.size >= 9 }?.let { fields ->
                val songId = unescape(fields[0])
                    .takeIf { it.isNotBlank() } ?: return@let null
                PodcastEntry(
                    songId = songId,
                    title = unescape(fields[1]),
                    artist = unescape(fields[2]),
                    durationMs = fields[3].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                    progressMs = fields[4].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                    finished = fields[5] == "1",
                    updatedAtMs = fields[6].toLongOrNull() ?: 0L,
                    bookmarks = decodeBookmarks(fields[7]),
                    chapters = decodeChapters(fields[8]),
                )
            }
        }

    private fun decodeBookmarks(raw: String): List<PodcastBookmark> =
        raw.split(';').filter { it.isNotBlank() }.mapNotNull { item ->
            val parts = item.split(',', limit = 3)
            val position = parts.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            PodcastBookmark(
                positionMs = position.coerceAtLeast(0L),
                createdAtMs = parts.getOrNull(1)?.toLongOrNull() ?: 0L,
                note = unescape(parts.getOrNull(2).orEmpty()),
            )
        }.sortedBy { it.positionMs }

    private fun decodeChapters(raw: String): List<PodcastChapter> =
        raw.split(';').filter { it.isNotBlank() }.mapNotNull { item ->
            val parts = item.split(',', limit = 2)
            val start = parts.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            PodcastChapter(
                startMs = start.coerceAtLeast(0L),
                title = unescape(parts.getOrNull(1).orEmpty()).ifBlank { "章节" },
                embedded = false,
            )
        }.sortedBy { it.startMs }

    private fun escape(text: String): String = buildString(text.length) {
        for (char in text) {
            when (char) {
                '%' -> append("%25")
                '\t' -> append("%09")
                '\n' -> append("%0A")
                '\r' -> append("%0D")
                ';' -> append("%3B")
                ',' -> append("%2C")
                else -> append(char)
            }
        }
    }

    private fun unescape(text: String): String {
        if ('%' !in text) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            if (text[i] == '%' && i + 2 < text.length) {
                val code = text.substring(i + 1, i + 3).toIntOrNull(16)
                if (code != null) {
                    out.append(code.toChar())
                    i += 3
                    continue
                }
            }
            out.append(text[i])
            i++
        }
        return out.toString()
    }
}

/** ID3v2 CHAP 帧解析（MP3 播客/有声书内嵌章节）。 */
object Id3ChapterParser {

    fun parse(bytes: ByteArray): List<PodcastChapter> {
        if (bytes.size < 10) return emptyList()
        if (bytes[0] != 'I'.code.toByte() ||
            bytes[1] != 'D'.code.toByte() ||
            bytes[2] != '3'.code.toByte()
        ) {
            return emptyList()
        }
        val major = bytes[3].toInt() and 0xFF
        if (major != 3 && major != 4) return emptyList()
        val tagSize = synchsafe(bytes, 6)
        val tagEnd = minOf(bytes.size, 10 + tagSize)
        val chapters = mutableListOf<PodcastChapter>()
        var offset = 10
        // 扩展头（v2.3 flag 0x40 / v2.4 flag 0x40）跳过，播客文件少见但不能错位
        if (bytes[5].toInt() and 0x40 != 0 && offset + 4 <= tagEnd) {
            val extSize = if (major == 4) synchsafe(bytes, offset) else u32(bytes, offset) + 4
            offset += extSize.coerceAtLeast(0)
        }
        while (offset + 10 <= tagEnd) {
            val frameId = String(bytes, offset, 4, Charsets.US_ASCII)
            if (frameId.any { it !in 'A'..'Z' && it !in '0'..'9' }) break
            val frameSize = if (major == 4) {
                synchsafe(bytes, offset + 4)
            } else {
                u32(bytes, offset + 4)
            }
            val frameStart = offset + 10
            if (frameSize < 0 || frameStart + frameSize > tagEnd) break
            if (frameId == "CHAP") {
                parseChap(bytes, frameStart, frameSize, major)?.let { chapters += it }
            }
            offset = frameStart + frameSize
        }
        return chapters.sortedBy { it.startMs }
    }

    private fun parseChap(
        bytes: ByteArray,
        start: Int,
        size: Int,
        major: Int,
    ): PodcastChapter? {
        val end = start + size
        var cursor = start
        // elementID：null 结尾的 Latin-1 串
        while (cursor < end && bytes[cursor] != 0.toByte()) cursor++
        cursor++ // 跳过 null
        if (cursor + 16 > end) return null
        val startMs = u32(bytes, cursor).toLong() and 0xFFFF_FFFFL
        cursor += 16 // start/end/startOffset/endOffset 各 4 字节
        var title = ""
        while (cursor + 10 <= end) {
            val subId = String(bytes, cursor, 4, Charsets.US_ASCII)
            if (subId.any { it !in 'A'..'Z' && it !in '0'..'9' }) break
            val subSize = if (major == 4) synchsafe(bytes, cursor + 4) else u32(bytes, cursor + 4)
            val subStart = cursor + 10
            if (subSize < 0 || subStart + subSize > end) break
            if (subId == "TIT2" && subSize > 1) {
                title = decodeText(bytes, subStart, subSize)
            }
            cursor = subStart + subSize
        }
        return PodcastChapter(
            startMs = startMs,
            title = title.trim().ifBlank { "章节" },
            embedded = true,
        )
    }

    /** ID3 文本帧：首字节编码标记 0=Latin-1 1=UTF-16(BOM) 2=UTF-16BE 3=UTF-8 */
    private fun decodeText(bytes: ByteArray, start: Int, size: Int): String {
        val encoding = bytes[start].toInt() and 0xFF
        val charset = when (encoding) {
            1 -> Charsets.UTF_16
            2 -> Charsets.UTF_16BE
            3 -> Charsets.UTF_8
            else -> Charsets.ISO_8859_1
        }
        return String(bytes, start + 1, size - 1, charset)
            .trim('\u0000', ' ', '\t', '\n', '\r')
    }

    private fun synchsafe(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)

    private fun u32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
}
