package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongNote
import kotlinx.coroutines.flow.StateFlow

/**
 * 时间戳音乐笔记的存取端口（实现在 app 层，SharedPreferences 一份文本）。
 *
 * 写入口只有用户亲手增删改时才调用，不节流问题；全量进备份
 * （见 ExtraAppSettings.songNotesText），不上传。
 */
interface SongNoteRepository {

    /** 全部笔记（已清洗、按最近编辑倒序）；UI 按歌过滤用 SongNoteLogic.forSong */
    val notes: StateFlow<List<SongNote>>

    /** 在当前歌曲的 [positionMs] 处记一条；文本为空不落盘，返回 null */
    fun add(song: Song, positionMs: Long, text: String): SongNote?

    /** 改文本（位置不变）；文本清空不保存，返回 false 引导用户走删除 */
    fun edit(id: String, text: String): Boolean

    fun remove(id: String)
}
