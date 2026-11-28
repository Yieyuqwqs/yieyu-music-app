package com.yieyu.music

import androidx.lifecycle.ViewModel
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val player: MusicPlayer,
    private val favorites: FavoriteRepository,
) : ViewModel() {

    val state: StateFlow<PlaybackState> = player.state

    private val _favorites = MutableStateFlow(favorites.favorites())
    val favoriteSongs: StateFlow<List<Song>> = _favorites.asStateFlow()

    fun playAt(index: Int) {
        player.playAt(index)
    }

    fun playFavorite(song: Song) {
        player.play(song, _favorites.value)
    }

    fun removeFavorite(song: Song) {
        favorites.toggle(song)
        _favorites.value = favorites.favorites()
    }

    fun refresh() {
        _favorites.value = favorites.favorites()
    }
}
