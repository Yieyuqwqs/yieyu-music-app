package com.yieyu.music

import androidx.lifecycle.ViewModel
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

/**
 * 歌单页。[snapshot] 直接来自仓库的 StateFlow，界面不再手动 refresh()——
 * 以前那种"改完自己再读一遍"的写法，只要漏一次就会显示旧数据。
 */
@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val player: MusicPlayer,
    private val library: LibraryRepository,
    private val downloads: DownloadRepository,
) : ViewModel() {

    /**
     * 播放状态原始流。界面不要整份收集（position 每秒变会整页重组），
     * 用 rememberNowPlaying map+distinct 后只拿当前曲/播放/缓冲三件事。
     */
    val playbackState: StateFlow<PlaybackState> = player.state

    /** 上次选择的下载音质（与设置页默认音质同一份），菜单音质板块高亮它 */
    val downloadQuality: StateFlow<AudioQuality> = downloads.downloadQuality

    val snapshot: StateFlow<LibrarySnapshot> = library.snapshot

    fun playAt(index: Int) {
        player.playAt(index)
    }

    /** 从任意列表开始播：队列就是这份列表，之后上一首/下一首不会跑到别的地方去 */
    fun playFrom(list: List<Song>, song: Song) {
        player.play(song, list)
    }

    fun toggleFavorite(song: Song) {
        library.toggleFavorite(song)
    }

    /** 从最近播放移除一条（真删落盘，不回弹） */
    fun removeRecent(song: Song) {
        library.removeRecent(song)
    }

    /** 撤销移除：按原播放时间记回去，回到原来的位置而不是置顶 */
    fun restoreRecent(record: com.yieyu.core.domain.model.PlayRecord) {
        library.recordPlayed(record.song, record.playedAt)
    }

    /** 清空最近播放（收藏/歌单不动） */
    fun clearRecents() {
        library.clearRecents()
    }

    fun playNext(song: Song) = player.playNext(song)

    fun enqueue(song: Song) = player.enqueue(song)

    /** 单曲下载（菜单里点）：返回实际新增数，界面据此提示；异常返回 -1 */
    fun download(song: Song, quality: AudioQuality): Int =
        catching { downloads.enqueueRememberingQuality(listOf(song), quality) }.getOrElse { -1 }

    /** 返回 false 表示名字空白或超出上限，界面据此提示 */
    fun createPlaylist(name: String): Boolean = library.createPlaylist(name) != null

    /** 返回 false 表示歌单不存在或这首歌已在里面 */
    fun addToPlaylist(playlistId: String, song: Song): Boolean =
        library.addToPlaylist(playlistId, song)

    /**
     * 新建歌单并把歌加进去（一步到位）。
     * 以前界面只调了 createPlaylist 就提示「已新建并加入」，歌其实静默丢了。
     * 返回 false 表示创建失败（名字空白/超上限）或加入失败。
     */
    fun createPlaylistAndAdd(name: String, song: Song): Boolean {
        val created = library.createPlaylist(name) ?: return false
        return library.addToPlaylist(created.id, song)
    }
}
