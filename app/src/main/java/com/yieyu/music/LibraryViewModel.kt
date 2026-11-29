package com.yieyu.music

import androidx.lifecycle.ViewModel
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.Song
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
) : ViewModel() {

    val state: StateFlow<PlaybackState> = player.state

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

    /** 返回 false 表示名字空白或超出上限，界面据此提示 */
    fun createPlaylist(name: String): Boolean = library.createPlaylist(name) != null

    /** 返回 false 表示歌单不存在或这首歌已在里面 */
    fun addToPlaylist(playlistId: String, song: Song): Boolean =
        library.addToPlaylist(playlistId, song)
}
