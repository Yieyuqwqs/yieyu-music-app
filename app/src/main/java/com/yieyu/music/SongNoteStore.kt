package com.yieyu.music

import android.content.Context
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongNote
import com.yieyu.core.domain.model.SongNoteCodec
import com.yieyu.core.domain.model.SongNoteLogic
import com.yieyu.core.domain.repository.SongNoteRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

/**
 * 时间戳音乐笔记落盘：SharedPreferences 一份文本（编解码在 domain）。
 * 只存本机、不上传；写入只发生在用户亲手增删改时。进备份
 * （ExtraAppSettings.songNotesText），恢复时整体替换。
 */
@Singleton
class SongNoteStore @Inject constructor(
    @ApplicationContext context: Context,
) : SongNoteRepository {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _notes = MutableStateFlow(
        SongNoteCodec.decode(prefs.getString(KEY, null)),
    )
    override val notes: StateFlow<List<SongNote>> = _notes.asStateFlow()

    override fun add(song: Song, positionMs: Long, text: String): SongNote? {
        if (text.isBlank()) return null
        val now = System.currentTimeMillis()
        val note = SongNote(
            id = SongNoteLogic.newId(now, _notes.value),
            sourceName = song.source.name,
            songId = song.id,
            songTitle = song.title,
            songArtist = song.artist,
            positionMs = positionMs,
            text = text,
            createdAtMs = now,
            updatedAtMs = now,
        )
        persist(SongNoteLogic.upsert(_notes.value, note))
        return _notes.value.firstOrNull { it.id == note.id }
    }

    override fun edit(id: String, text: String): Boolean {
        if (text.isBlank()) return false
        val existing = _notes.value.firstOrNull { it.id == id } ?: return false
        persist(
            SongNoteLogic.upsert(
                _notes.value,
                existing.copy(
                    text = text,
                    updatedAtMs = System.currentTimeMillis(),
                ),
            ),
        )
        return true
    }

    override fun remove(id: String) {
        persist(SongNoteLogic.remove(_notes.value, id))
    }

    /** 备份导出文本（当前全部笔记） */
    fun exportText(): String = SongNoteCodec.encode(_notes.value)

    /** 备份恢复：解码清洗后整体替换并落盘 */
    fun importText(text: String) {
        persist(SongNoteCodec.decode(text))
    }

    private fun persist(next: List<SongNote>) {
        val clean = SongNoteLogic.sanitize(next)
        _notes.value = clean
        prefs.edit().putString(KEY, SongNoteCodec.encode(clean)).apply()
    }

    private companion object {
        const val PREFS = "song_notes"
        const val KEY = "notes_v1"
    }
}
