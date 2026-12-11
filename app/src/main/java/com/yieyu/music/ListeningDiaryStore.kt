package com.yieyu.music

import android.content.Context
import com.yieyu.core.domain.model.DiaryEntry
import com.yieyu.core.domain.model.ListeningDiaryCodec
import com.yieyu.core.domain.model.ListeningDiaryLogic
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

/**
 * 听歌日记落盘：SharedPreferences 一份文本（编解码在 domain）。
 * 只存本机、不上传；写入只发生在用户亲手保存时，不节流问题。
 */
@Singleton
class ListeningDiaryStore @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _entries = MutableStateFlow(
        ListeningDiaryCodec.decode(prefs.getString(KEY, null)),
    )
    val entries: StateFlow<List<DiaryEntry>> = _entries.asStateFlow()

    fun save(entry: DiaryEntry) {
        val next = _entries.updateAndGet {
            ListeningDiaryLogic.upsert(it, entry)
        }
        prefs.edit().putString(KEY, ListeningDiaryCodec.encode(next)).apply()
    }

    /** 备份导出文本（当前全部条目） */
    fun exportText(): String = ListeningDiaryCodec.encode(_entries.value)

    /** 备份恢复：解码清洗后整体替换并落盘 */
    fun importText(text: String) {
        val decoded = ListeningDiaryCodec.decode(text)
        _entries.value = decoded
        prefs.edit().putString(KEY, ListeningDiaryCodec.encode(decoded)).apply()
    }

    fun remove(dayStartMs: Long) {
        val next = _entries.updateAndGet {
            ListeningDiaryLogic.remove(it, dayStartMs)
        }
        prefs.edit().putString(KEY, ListeningDiaryCodec.encode(next)).apply()
    }

    private companion object {
        const val PREFS = "listening_diary"
        const val KEY = "entries_v1"
    }
}
