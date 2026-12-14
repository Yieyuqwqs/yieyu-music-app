package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.Song

/** 从外部平台拉回来的歌单（元数据 + 全部曲目快照） */
data class ImportedPlaylist(
    val platform: MusicPlatform,
    val playlistId: String,
    val name: String,
    val creator: String? = null,
    val coverUrl: String? = null,
    /** 平台报的曲目总数；实际拿到的可能更少（下架/上限截断），差额要如实告诉用户 */
    val declaredTrackCount: Int = 0,
    val songs: List<Song> = emptyList(),
    /** 分享单曲导入（只有一首、来源平台可能无直连，播放走跨平台换源） */
    val isSingleSong: Boolean = false,
    /** 给用户看的来源说明（如「番茄分享页解析，播放时自动匹配其他平台音源」） */
    val note: String? = null,
) {
    /** 有曲目没拿到（下架或超过导入上限） */
    val missingCount: Int get() = (declaredTrackCount - songs.size).coerceAtLeast(0)
}

/** 导入失败，[message] 是可直接给用户看的人话 */
class PlaylistImportException(message: String) : Exception(message)

/** 歌单导入：按平台 + id 拉歌单详情（只读元数据）。 */
interface PlaylistImportRepository {

    /** 拉取歌单。失败抛 [PlaylistImportException]（人话原因）。曲目超过导入上限时截断并在
     * [ImportedPlaylist.missingCount] 里体现。 */
    suspend fun fetch(platform: MusicPlatform, playlistId: String): ImportedPlaylist

    /** 跟一次短链重定向，返回最终 URL（供链接解析器二次解析）。只允许已知短链域名与已知平台域名，
     * 失败抛 [PlaylistImportException]。 */
    suspend fun resolveShortLink(url: String): String
}
