package com.yieyu.music

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.ArtistDetail
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.CatalogRepository
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@HiltViewModel
class ArtistViewModel @Inject constructor(
    private val catalog: CatalogRepository,
    private val player: MusicPlayer,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    val artistId: String = savedStateHandle.get<String>(ARG_ID).orEmpty()

    data class State(
        val loading: Boolean = true,
        val artist: ArtistDetail? = null,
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
            val artist = runCatching { catalog.artist(artistId) }.getOrNull()
            _state.update {
                it.copy(
                    loading = false,
                    artist = artist,
                    error = if (artist == null) "歌手加载失败" else null,
                )
            }
        }
    }

    fun play(song: Song) {
        val songs = _state.value.artist?.hotSongs.orEmpty()
        if (songs.isEmpty()) return
        player.play(song, songs)
    }

    companion object {
        const val ARG_ID = "artistId"
    }
}
