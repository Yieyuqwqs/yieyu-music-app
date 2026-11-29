package com.yieyu.music

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.OnlinePlaylist
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.CatalogRepository
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 在线歌单详情。
 *
 * 分页：一个 200 首的歌单要翻 4 页，每页 50 首（实测批量详情接口的上限）。
 * 「整单存进我的歌单」会先把剩余页拉完再存，否则用户以为存了 200 首，其实只存了 50。
 */
@HiltViewModel
class OnlinePlaylistViewModel @Inject constructor(
    private val catalog: CatalogRepository,
    private val library: LibraryRepository,
    private val player: MusicPlayer,
    private val downloads: DownloadRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    val playlistId: String = savedStateHandle.get<String>(ARG_ID).orEmpty()

    data class State(
        val loading: Boolean = true,
        val header: OnlinePlaylist? = null,
        val songs: List<Song> = emptyList(),
        val hasMore: Boolean = false,
        val loadingMore: Boolean = false,
        val saving: Boolean = false,
        val error: String? = null,
        val message: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            val header = runCatching { catalog.playlist(playlistId) }.getOrNull()
            val page = runCatching { catalog.playlistSongs(playlistId, 0, PAGE_SIZE) }.getOrNull()
            if (header == null && page == null) {
                _state.update { it.copy(loading = false, error = "歌单加载失败") }
                return@launch
            }
            _state.update {
                it.copy(
                    loading = false,
                    header = header,
                    songs = page?.songs.orEmpty(),
                    hasMore = page?.hasMore == true,
                )
            }
        }
    }

    fun loadMore() {
        val current = _state.value
        if (!current.hasMore || current.loading || current.loadingMore) return
        viewModelScope.launch {
            _state.update { it.copy(loadingMore = true) }
            val page = runCatching {
                catalog.playlistSongs(playlistId, current.songs.size, PAGE_SIZE)
            }.getOrNull()
            _state.update {
                it.copy(
                    loadingMore = false,
                    songs = it.songs + page?.songs.orEmpty(),
                    hasMore = page?.hasMore == true,
                )
            }
        }
    }

    fun play(song: Song) {
        val songs = _state.value.songs
        if (songs.isEmpty()) return
        player.play(song, songs)
    }

    fun playAll() {
        val songs = _state.value.songs
        songs.firstOrNull()?.let { player.play(it, songs) }
    }

    /**
     * 整单存进自己的歌单：先补齐剩余页，再一次性批量写入。
     * 名称沿用在线歌单名；已存在同名歌单时不合并，直接再建一个（合并会让"我刚存的"变成两份混在一起）。
     */
    fun saveToLibrary() {
        val current = _state.value
        if (current.saving) return
        if (current.songs.isEmpty()) {
            _state.update { it.copy(message = "这个歌单还没有歌曲") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(saving = true) }
            val all = current.songs.toMutableList()
            var hasMore = current.hasMore
            var guard = 0
            while (hasMore && guard < MAX_AUTO_PAGES) {
                guard++
                val page = runCatching { catalog.playlistSongs(playlistId, all.size, PAGE_SIZE) }.getOrNull()
                if (page == null || page.songs.isEmpty()) {
                    hasMore = false
                    break
                }
                all += page.songs
                hasMore = page.hasMore
                _state.update { it.copy(songs = all.toList(), hasMore = hasMore) }
            }

            val name = current.header?.name?.takeIf { it.isNotBlank() } ?: "在线歌单"
            val created = library.createPlaylist(name)
            if (created == null) {
                _state.update { it.copy(saving = false, message = "创建歌单失败") }
                return@launch
            }
            val added = library.addAllToPlaylist(created.id, all)
            _state.update {
                it.copy(saving = false, message = "已存为「${created.name}」$added 首")
            }
        }
    }

    /** 整单加入下载队列（已存在的会被跳过，不重复下载） */
    fun downloadAll() {
        val songs = _state.value.songs
        if (songs.isEmpty()) {
            _state.update { it.copy(message = "这个歌单还没有歌曲") }
            return
        }
        val added = downloads.enqueue(songs)
        _state.update {
            it.copy(message = if (added == 0) "这些歌已经在下载队列里了" else "已加入下载队列 $added 首")
        }
    }

    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    companion object {
        const val ARG_ID = "onlinePlaylistId"
        const val PAGE_SIZE = 50

        /** 自动补页的上限：防止接口 hasMore 一直为 true 时无限翻 */
        private const val MAX_AUTO_PAGES = 20
    }
}
