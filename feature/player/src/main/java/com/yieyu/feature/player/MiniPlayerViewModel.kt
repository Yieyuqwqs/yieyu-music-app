package com.yieyu.feature.player

import androidx.lifecycle.viewModelScope
import com.yieyu.core.mvi.MviViewModel
import com.yieyu.core.mvi.Reducer
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

@HiltViewModel
class MiniPlayerViewModel @Inject constructor(
    private val player: MusicPlayer,
) : MviViewModel<MiniPlayerUiState, MiniPlayerIntent, MiniPlayerEffect>(MiniPlayerUiState()) {

    override val reducer: Reducer<MiniPlayerUiState, MiniPlayerIntent> = MiniPlayerReducer

    init {
        viewModelScope.launch {
            player.state.collect { dispatch(MiniPlayerIntent.PlaybackUpdated(it)) }
        }
    }

    override suspend fun process(intent: MiniPlayerIntent) {
        when (intent) {
            MiniPlayerIntent.TogglePlay -> player.toggle()
            MiniPlayerIntent.Next -> player.next()
            MiniPlayerIntent.Previous -> player.previous()
            else -> Unit
        }
    }
}
