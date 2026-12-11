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

    /** 逐 tick 进度独立流：只有 MiniPlayer 进度线叶子收集，整条不跟着重组 */
    val positionMs: kotlinx.coroutines.flow.StateFlow<Long> = player.positionMs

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
            MiniPlayerIntent.Retry -> player.retryCurrent()
            else -> Unit
        }
    }
}
