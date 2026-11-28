package com.yieyu.music

import androidx.lifecycle.ViewModel
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val player: MusicPlayer,
) : ViewModel() {

    val state: StateFlow<PlaybackState> = player.state

    fun playAt(index: Int) {
        player.playAt(index)
    }
}
