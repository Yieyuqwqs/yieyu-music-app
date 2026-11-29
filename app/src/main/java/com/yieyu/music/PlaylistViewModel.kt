package com.yieyu.music

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

/**
 * 自建歌单详情页。
 *
 * 歌单 id 从导航参数取（[SavedStateHandle]），歌单本身始终从仓库快照里查——
 * 不缓存副本，所以在这里删一首歌，返回上一页、进播放页，看到的都是同一份数据。
 */
@HiltViewModel
class PlaylistViewModel @Inject constructor(
    private val library: LibraryRepository,
    private val player: MusicPlayer,
    private val downloads: DownloadRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    val playlistId: String = savedStateHandle.get<String>("playlistId").orEmpty()

    val snapshot: StateFlow<LibrarySnapshot> = library.snapshot

    fun playlist(): UserPlaylist? = library.playlist(playlistId)

    fun playAll(songs: List<Song>) {
        songs.firstOrNull()?.let { player.play(it, songs) }
    }

    fun play(songs: List<Song>, song: Song) {
        player.play(song, songs)
    }

    fun remove(song: Song) {
        library.removeFromPlaylist(playlistId, song.id)
    }

    fun rename(name: String) {
        library.renamePlaylist(playlistId, name)
    }

    /** 整个歌单加入下载队列 */
    fun downloadAll(songs: List<Song>) {
        if (songs.isNotEmpty()) downloads.enqueue(songs)
    }

    fun delete() {
        library.deletePlaylist(playlistId)
    }
}
