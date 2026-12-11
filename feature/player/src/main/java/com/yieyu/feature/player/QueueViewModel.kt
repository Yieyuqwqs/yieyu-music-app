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
class QueueViewModel @Inject constructor(
    private val player: MusicPlayer,
) : MviViewModel<QueueUiState, QueueIntent, QueueEffect>(QueueUiState()) {

    override val reducer: Reducer<QueueUiState, QueueIntent> = QueueReducer

    init {
        viewModelScope.launch {
            player.state.collect { dispatch(QueueIntent.PlaybackUpdated(it)) }
        }
    }

    override suspend fun process(intent: QueueIntent) {
        when (intent) {
            is QueueIntent.SongClicked -> player.playAt(intent.index)
            QueueIntent.CyclePlayMode -> player.setPlayMode(currentState().playMode)
            is QueueIntent.Remove -> player.removeFromQueue(intent.index)
            is QueueIntent.Move -> player.moveInQueue(intent.from, intent.to)
            QueueIntent.ClearQueue -> player.clearQueue()
            else -> Unit
        }
    }
}
