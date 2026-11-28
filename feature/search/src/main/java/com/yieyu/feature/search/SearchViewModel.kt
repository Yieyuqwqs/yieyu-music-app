package com.yieyu.feature.search

import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.usecase.SearchMusicUseCase
import com.yieyu.core.mvi.MviViewModel
import com.yieyu.core.mvi.Reducer
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

@HiltViewModel
class SearchViewModel @Inject constructor(
    private val searchMusic: SearchMusicUseCase,
    private val player: MusicPlayer,
) : MviViewModel<SearchUiState, SearchIntent, SearchEffect>(SearchUiState()) {

    override val reducer: Reducer<SearchUiState, SearchIntent> = SearchReducer

    init {
        // 播放器状态是外部状态源，收敛进同一个 UiState
        viewModelScope.launch {
            player.state.collect { playback ->
                reduce {
                    it.copy(
                        nowPlaying = playback.currentSong,
                        isPlaying = playback.isPlaying,
                    )
                }
            }
        }
    }

    override suspend fun process(intent: SearchIntent) {
        when (intent) {
            is SearchIntent.Submit -> search()
            is SearchIntent.SongClicked -> startPlayback(intent)
            else -> Unit
        }
    }

    private suspend fun search() {
        val keyword = currentState().keyword.trim()
        if (keyword.isEmpty()) return

        searchMusic(keyword)
            .onSuccess { songs ->
                dispatch(SearchIntent.ResultArrived(songs))
                if (songs.isEmpty()) sendEffect(SearchEffect.ShowMessage("没有找到结果"))
            }
            .onFailure { error ->
                dispatch(SearchIntent.Failed)
                sendEffect(SearchEffect.ShowMessage(error.message ?: "搜索失败"))
            }
    }

    private fun startPlayback(intent: SearchIntent.SongClicked) {
        val songs = currentState().songs
        val index = intent.index.takeIf { it in songs.indices }
            ?: songs.indexOfFirst { it.id == intent.song.id }

        if (index < 0) {
            player.play(intent.song)
        } else {
            player.setQueue(songs, index)
        }
    }
}
