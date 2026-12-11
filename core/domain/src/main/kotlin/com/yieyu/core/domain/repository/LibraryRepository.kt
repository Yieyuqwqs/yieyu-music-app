package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.PlayRecord
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import kotlinx.coroutines.flow.StateFlow

/**
 * 用户库：收藏、最近播放、自建歌单。
 *
 * 三条约定，UI 层可以直接依赖：
 * 1. **读是同步的**：`snapshot` 永远是最新内存态，取列表不用 suspend，也不发网络请求；
 * 2. **写是同步生效、异步落盘**：调用立刻反映到 `snapshot`，磁盘写入在后台排队。
 *    App 被系统杀掉最多丢最后一次写，不会丢整个库；
 * 3. **不抛异常**：本地文件坏了就退回上一次成功的快照，绝不让首页因此崩掉。
 */
interface LibraryRepository {

    /** 单一事实来源；UI 用 collectAsStateWithLifecycle 订阅即可 */
    val snapshot: StateFlow<LibrarySnapshot>

    /** 收藏（我喜欢的），新的在前 */
    val favorites: List<Song>

    fun isFavorite(songId: String): Boolean

    /** 按「平台 + id」复合键判断（同 id 不同平台是两首歌） */
    fun isFavorite(song: Song): Boolean = isFavorite(song.id)

    fun toggleFavorite(song: Song)

    /** 最近播放，新的在前，上限 [LibrarySnapshot.MAX_RECENTS] */
    val recents: List<PlayRecord>

    /** 同一首歌重复播放只保留一条（时间刷新、位置提到最前） */
    fun recordPlayed(song: Song, nowMs: Long = System.currentTimeMillis())

    /**
     * 从最近播放移除一条（按平台+id 复合键，只删这个平台的那首）。
     * 真删并落盘，重启不会回弹；正在播的这首被删后不会立刻被记录器补回来
     * （记录器按播放会话去重），下次重新播放才会再进最近。
     * 撤销移除用 [recordPlayed] 传回原 playedAt 即可回到原位置。
     */
    fun removeRecent(song: Song)

    /** 清空最近播放（收藏/歌单不动）；真删并落盘 */
    fun clearRecents()

    val playlists: List<UserPlaylist>

    fun playlist(id: String): UserPlaylist?

    /**
     * 新建歌单。名字会 trim；空白名或超出数量上限返回 null（调用方据此提示，不静默失败）。
     */
    fun createPlaylist(name: String, nowMs: Long = System.currentTimeMillis()): UserPlaylist?

    fun renamePlaylist(id: String, name: String, nowMs: Long = System.currentTimeMillis())

    /**
     * 设置/清除歌单自定义封面。[coverPath] 是本机文件地址（file://），
     * null = 恢复默认（借首曲封面）。文件本身的写入/删除由调用方负责，
     * 这里只记路径并落盘。
     */
    fun setPlaylistCover(
        id: String,
        coverPath: String?,
        nowMs: Long = System.currentTimeMillis(),
    )

    fun deletePlaylist(id: String)

    /** 加入歌单；已存在（同平台同 id）返回 false，不重复插入 */
    fun addToPlaylist(
        playlistId: String,
        song: Song,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean

    /**
     * 批量加入歌单，返回实际新增的条数（重复的跳过）。
     *
     * 歌单不存在返回 0。批量而不是循环单首：`n` 首单曲调用会触发 `n` 次落盘。
     */
    fun addAllToPlaylist(
        playlistId: String,
        songs: List<Song>,
        nowMs: Long = System.currentTimeMillis(),
    ): Int

    fun removeFromPlaylist(
        playlistId: String,
        songId: String,
        nowMs: Long = System.currentTimeMillis(),
    )

    /** 按复合键移除：只删这个平台的那首，不误伤同 id 的其它平台歌曲 */
    fun removeFromPlaylist(
        playlistId: String,
        song: Song,
        nowMs: Long = System.currentTimeMillis(),
    ) = removeFromPlaylist(playlistId, song.id, nowMs)

    /**
     * 整体替换用户库（备份恢复用）。调用方负责先算好合并/覆盖的结果；
     * 实现仍会过一遍清洗（去重/截断），脏数据进不了内存态。
     */
    fun replaceSnapshot(snapshot: LibrarySnapshot)
}
