package com.yieyu.core.player.data

import android.content.Context
import android.net.Uri
import com.yieyu.core.domain.model.Id3ChapterParser
import com.yieyu.core.domain.model.PodcastBookmark
import com.yieyu.core.domain.model.PodcastChapter
import com.yieyu.core.domain.model.PodcastEntry
import com.yieyu.core.domain.model.PodcastEntryCodec
import com.yieyu.core.domain.model.PodcastLogic
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.repository.localUriString
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 播客记录存储：进度 / 书签 / 手动章节，SharedPreferences 一键整表
 * （编解码在 domain [PodcastEntryCodec]，可单测）。
 *
 * 条目数有上限（[PodcastLogic.MAX_ENTRIES]），整表读写都是小数据，
 * 同步读写零协程开销——播放器主路径（切歌续播决策）要同步拿到。
 * [entries] 流给资料库「继续听」列表与播放页书签/章节面板订阅。
 */
@Singleton
class PodcastStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _entries = MutableStateFlow(
        PodcastEntryCodec.decode(prefs.getString(KEY_ENTRIES, null)),
    )
    val entries: StateFlow<List<PodcastEntry>> = _entries.asStateFlow()

    fun entry(songId: String): PodcastEntry? =
        _entries.value.firstOrNull { it.songId == songId }

    /**
     * 记录进度（播客模式 + 本地/已下载内容才调用）。
     * 播完（距结尾 <10s）清零并标记 finished，下次从头；
     * 刚开头（<5s）不建条目——误点一首歌不该污染继续听列表，
     * 但已有条目时把进度更新回小值（用户拖回开头重听是明确意图）。
     */
    fun recordProgress(song: Song, positionMs: Long, durationMs: Long) {
        if (!song.isLocalFile()) return
        val existing = entry(song.id)
        if (existing == null && positionMs < PodcastLogic.MIN_RESUME_MS) return
        val finished = PodcastLogic.isFinishedAt(positionMs, durationMs)
        val updated = (existing ?: PodcastEntry(songId = song.id, title = song.title))
            .copy(
                title = song.title,
                artist = song.artist,
                durationMs = if (durationMs > 0L) durationMs else song.durationMs,
                progressMs = if (finished) 0L else positionMs.coerceAtLeast(0L),
                finished = finished,
                updatedAtMs = System.currentTimeMillis(),
            )
        upsert(updated)
    }

    fun addBookmark(song: Song, positionMs: Long, note: String = ""): Boolean {
        if (!song.isLocalFile()) return false
        val existing = ensureEntry(song)
        val bookmarks = PodcastLogic.addBookmark(
            existing.bookmarks,
            PodcastBookmark(positionMs, note, System.currentTimeMillis()),
        )
        if (bookmarks == existing.bookmarks) return false
        upsert(existing.copy(bookmarks = bookmarks, updatedAtMs = System.currentTimeMillis()))
        return true
    }

    fun removeBookmark(songId: String, positionMs: Long) {
        val existing = entry(songId) ?: return
        upsert(
            existing.copy(
                bookmarks = existing.bookmarks.filter {
                    kotlin.math.abs(it.positionMs - positionMs) >= 1_000L
                },
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    fun addChapter(
        song: Song,
        startMs: Long,
        title: String,
        embedded: List<PodcastChapter> = emptyList(),
    ): Boolean {
        if (!song.isLocalFile()) return false
        val existing = ensureEntry(song)
        val chapters = PodcastLogic.addChapter(
            existing.chapters,
            PodcastChapter(startMs, title),
            embedded,
        )
        if (chapters == existing.chapters) return false
        upsert(existing.copy(chapters = chapters, updatedAtMs = System.currentTimeMillis()))
        return true
    }

    fun removeChapter(songId: String, startMs: Long) {
        val existing = entry(songId) ?: return
        upsert(
            existing.copy(
                chapters = existing.chapters.filter {
                    kotlin.math.abs(it.startMs - startMs) >= 1_000L
                },
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    /** 删一条记录（进度/书签/手动章节一起删，文件本身不动） */
    fun removeEntry(songId: String) {
        save(_entries.value.filter { it.songId != songId })
    }

    /**
     * 读内嵌章节（MP3 ID3 CHAP）：只读文件头最多 [HEAD_BYTES]，
     * 读不到/不是 MP3 返回空表。调用方放 IO 线程。
     */
    fun loadEmbeddedChapters(song: Song): List<PodcastChapter> {
        val uriString = song.localUriString() ?: return emptyList()
        return runCatching {
            context.contentResolver.openInputStream(Uri.parse(uriString))?.use { input ->
                val buffer = ByteArray(HEAD_BYTES)
                var read = 0
                while (read < HEAD_BYTES) {
                    val count = input.read(buffer, read, HEAD_BYTES - read)
                    if (count < 0) break
                    read += count
                    // ID3 头先到：标签大小已知且已读全就提前停，不必读满 4MB
                    if (read >= 10 && isId3(buffer)) {
                        val tagSize = 10 + synchsafe(buffer, 6)
                        if (read >= tagSize) {
                            return@use Id3ChapterParser.parse(buffer.copyOf(tagSize))
                        }
                    } else if (read >= 3 && !isId3(buffer)) {
                        return@use emptyList()
                    }
                }
                Id3ChapterParser.parse(buffer.copyOf(read))
            } ?: emptyList()
        }.getOrDefault(emptyList())
    }

    private fun ensureEntry(song: Song): PodcastEntry =
        entry(song.id) ?: PodcastEntry(
            songId = song.id,
            title = song.title,
            artist = song.artist,
            durationMs = song.durationMs,
            updatedAtMs = System.currentTimeMillis(),
        ).also { upsert(it) }

    private fun upsert(entry: PodcastEntry) {
        val next = PodcastLogic.pruneEntries(
            _entries.value.filter { it.songId != entry.songId } + entry,
        )
        save(next)
    }

    private fun save(entries: List<PodcastEntry>) {
        _entries.value = entries
        prefs.edit().putString(KEY_ENTRIES, PodcastEntryCodec.encode(entries)).apply()
    }

    private fun isId3(bytes: ByteArray): Boolean =
        bytes[0] == 'I'.code.toByte() &&
            bytes[1] == 'D'.code.toByte() &&
            bytes[2] == '3'.code.toByte()

    private fun synchsafe(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)

    private companion object {
        const val PREFS = "podcast_entries"
        const val KEY_ENTRIES = "entries_v1"

        /** ID3 标签一般 <1MB（封面大的到几 MB）；4MB 上限防把整首歌读进内存 */
        const val HEAD_BYTES = 4 * 1024 * 1024
    }
}
