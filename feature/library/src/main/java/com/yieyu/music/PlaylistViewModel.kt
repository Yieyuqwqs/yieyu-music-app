package com.yieyu.music

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.yieyu.core.domain.util.catching
import com.yieyu.core.domain.util.DownloadQueueMessage

/** 自建歌单详情页。歌单 id 从导航参数取（[SavedStateHandle]），歌单本身始终从仓库快照里查——不缓存副本，
 * 所以在这里删一首歌，返回上一页、进播放页，看到的都是同一份数据。 */
@HiltViewModel
class PlaylistViewModel @Inject constructor(
    private val library: LibraryRepository,
    private val player: MusicPlayer,
    private val downloads: DownloadRepository,
    private val favorites: FavoriteRepository,
    private val coverStore: PlaylistCoverStore,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    // 监听导航 id 流：singleTop 复用 ViewModel 换 id 时界面跟着换，不停在旧歌单
    val playlistIdFlow: StateFlow<String> = savedStateHandle.getStateFlow("playlistId", "")
    val playlistId: String get() = playlistIdFlow.value

    val snapshot: StateFlow<LibrarySnapshot> = library.snapshot

    /** 列表高亮用；界面 map+distinct 后再收集，position 跳动不重组整页 */
    val playbackState: StateFlow<PlaybackState> = player.state

    /** 上次选择的下载音质（与设置页默认音质同一份），菜单音质板块高亮它 */
    val downloadQuality: StateFlow<AudioQuality> = downloads.downloadQuality

    /** 一次性提示（下载结果等）：message + 序号，界面 Snackbar 展示后 consume */
    data class Message(val text: String? = null, val seq: Long = 0L)

    private val _message = MutableStateFlow(Message())
    val message: StateFlow<Message> = _message.asStateFlow()

    private fun showMessage(text: String) {
        _message.update { Message(text, it.seq + 1) }
    }

    fun consumeMessage(seq: Long) {
        _message.update { state ->
            state.takeIf { it.seq == seq }?.copy(text = null) ?: state
        }
    }

    fun playlist(): UserPlaylist? = library.playlist(playlistId)

    fun playAll(songs: List<Song>) {
        songs.firstOrNull()?.let { player.play(it, songs) }
    }

    fun play(songs: List<Song>, song: Song) {
        player.play(song, songs)
    }

    fun playNext(song: Song) = player.playNext(song)

    fun enqueue(song: Song) = player.enqueue(song)

    fun toggleFavorite(song: Song) = favorites.toggle(song)

    /** 单曲下载（菜单里点）：结果走 message 提示，不静默 */
    fun download(song: Song, quality: AudioQuality) {
        val added = catching { downloads.enqueueRememberingQuality(listOf(song), quality) }.getOrElse { error ->
            showMessage("加入下载队列失败：${error.message ?: "未知错误"}")
            return
        }
        showMessage(DownloadQueueMessage.single(added, quality.label))
    }

    /** 撤销删歌：加回歌单（位置变到末尾，仓库没有按下标插入的接口） */
    fun restore(song: Song) {
        library.addToPlaylist(playlistId, song)
    }

    fun remove(song: Song) {
        // 复合键版：只删这个平台的那首，不误伤同 id 的其它平台歌曲
        library.removeFromPlaylist(playlistId, song)
    }

    fun rename(name: String) {
        library.renamePlaylist(playlistId, name)
    }

    /** 整个歌单加入下载队列；added 数要报给用户，以前点了毫无反馈 */
    fun downloadAll(songs: List<Song>) {
        songs.isEmpty().takeIf { it }?.let { _ -> return }
        val added = catching { downloads.enqueue(songs) }.getOrElse { error ->
            showMessage("加入下载队列失败：${error.message ?: "未知错误"}")
            return
        }
        showMessage(
            DownloadQueueMessage.batch(added),
        )
    }

    fun delete() {
        // 歌单没了，自定义封面文件也别留孤儿
        coverStore.deleteCover(playlist()?.customCoverPath)
        library.deletePlaylist(playlistId)
    }

    // ---- 多选批量 ----

    /** 批量从本歌单移除，返回实际移除数 */
    fun removeAll(songs: List<Song>): Int {
        val before = playlist()?.songs?.size ?: return 0
        songs.forEach { library.removeFromPlaylist(playlistId, it) }
        val after = playlist()?.songs?.size ?: 0
        return (before - after).coerceAtLeast(0)
    }

    /** 批量加入另一个歌单，返回实际新增数 */
    fun addAllToPlaylist(targetPlaylistId: String, songs: List<Song>): Int =
        library.addAllToPlaylist(targetPlaylistId, songs)

    /** 新建歌单并批量加入，返回实际新增数；建失败返回 -1 */
    fun createPlaylistAndAddAll(name: String, songs: List<Song>): Int {
        val created = library.createPlaylist(name) ?: return -1
        return library.addAllToPlaylist(created.id, songs)
    }

    /** 选图后降采样解码给裁剪界面；null = 读不到/格式不支持 */
    suspend fun decodeCoverForCrop(uri: Uri): Bitmap? = coverStore.decodeForCrop(uri)

    /** 裁剪确认：切图存盘 → 路径记进歌单并落盘；结果走 message 提示 */
    fun applyCover(
        bitmap: Bitmap,
        square: com.yieyu.core.domain.util.PlaylistCoverCrop.Square,
    ) {
        viewModelScope.launch {
            val path = coverStore.saveCropped(playlistId, bitmap, square)
            bitmap.recycle()
            path?.let { saved ->
                library.setPlaylistCover(playlistId, saved)
                // 新路径落盘后再清旧封面文件，顺序反了取消即断图
                coverStore.deleteStaleCovers(playlistId, saved)
                showMessage("歌单封面已更新")
            } ?: showMessage("封面保存失败，换一张图试试")
        }
    }

    /** 恢复默认封面（借首曲封面），并删掉自定义封面文件 */
    fun clearCover() {
        coverStore.deleteCover(playlist()?.customCoverPath)
        library.setPlaylistCover(playlistId, null)
        showMessage("已恢复默认封面")
    }
}
