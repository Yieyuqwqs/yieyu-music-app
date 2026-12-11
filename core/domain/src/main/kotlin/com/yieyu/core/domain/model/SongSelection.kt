package com.yieyu.core.domain.model

/**
 * 列表多选的纯逻辑（收藏 / 歌单共用，下载页已有自己的文件多选）。
 *
 * 选中集只存歌曲身份键（平台 + id），不存 Song 对象：
 * 列表数据刷新（删歌、排序变化）时按 [prune] 与现存列表取交集，
 * 不会出现「选中的歌已经不在列表里，批量操作却还对它动手」。
 */
object SongSelection {

    /** 歌曲身份键：同 id 不同平台是两首歌 */
    fun keyOf(song: Song): String = "${song.source.name}:${song.id}"

    /** 点选切换：已选取消、未选加入 */
    fun toggle(selected: Set<String>, song: Song): Set<String> {
        val key = keyOf(song)
        return if (key in selected) selected - key else selected + key
    }

    /** 全选当前列表（只选列表里真实存在的） */
    fun selectAll(songs: List<Song>): Set<String> =
        songs.mapTo(LinkedHashSet()) { keyOf(it) }

    /** 与现存列表取交集：列表里没了的选中项自动失效 */
    fun prune(selected: Set<String>, songs: List<Song>): Set<String> {
        if (selected.isEmpty()) return selected
        val alive = songs.mapTo(HashSet()) { keyOf(it) }
        return selected.filterTo(LinkedHashSet()) { it in alive }
    }

    /** 按列表当前顺序取出选中的歌（批量操作顺序与用户看到的一致） */
    fun selectedSongs(songs: List<Song>, selected: Set<String>): List<Song> =
        songs.filter { keyOf(it) in selected }
}
