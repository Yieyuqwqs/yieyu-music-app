package com.yieyu.music

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.AlbumDetail
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.CatalogRepository
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@HiltViewModel
class AlbumViewModel @Inject constructor(
    private val catalog: CatalogRepository,
    private val player: MusicPlayer,
    private val downloads: DownloadRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    val albumId: String = savedStateHandle.get<String>(ARG_ID).orEmpty()

    data class State(
        val loading: Boolean = true,
        val album: AlbumDetail? = null,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            val album = runCatching { catalog.album(albumId) }.getOrNull()
            _state.update {
                it.copy(
                    loading = false,
                    album = album,
                    error = if (album == null) "专辑加载失败" else null,
                )
            }
        }
    }

    fun play(song: Song) {
        val songs = _state.value.album?.songs.orEmpty()
        if (songs.isEmpty()) return
        player.play(song, songs)
    }

    fun playAll() {
        val songs = _state.value.album?.songs.orEmpty()
        songs.firstOrNull()?.let { player.play(it, songs) }
    }

    /** 整张专辑加入下载队列 */
    fun downloadAll() {
        val songs = _state.value.album?.songs.orEmpty()
        if (songs.isNotEmpty()) downloads.enqueue(songs)
    }

    companion object {
        const val ARG_ID = "albumId"
    }
}
