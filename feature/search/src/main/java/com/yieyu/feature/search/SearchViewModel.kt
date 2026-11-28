package com.yieyu.feature.search

import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.repository.SearchHistoryRepository
import com.yieyu.core.domain.repository.MusicSourceSettings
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
    private val historyRepository: SearchHistoryRepository,
    private val sourceSettings: MusicSourceSettings,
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
        dispatch(SearchIntent.LoadHistory)
        dispatch(SearchIntent.LoadSource)
    }

    override suspend fun process(intent: SearchIntent) {
        when (intent) {
            is SearchIntent.Submit -> runSearch(page = 1, keyword = currentState().keyword)

            is SearchIntent.Retry -> runSearch(page = 1, keyword = currentState().keyword)

            is SearchIntent.LoadMore -> runSearch(
                page = currentState().page + 1,
                keyword = currentState().keyword,
            )

            is SearchIntent.HistoryClicked -> {
                runSearch(page = 1, keyword = intent.keyword)
            }

            SearchIntent.LoadSource -> dispatch(
                SearchIntent.SourceLoaded(sourceSettings.source(), sourceSettings.baseUrl()),
            )

            is SearchIntent.ApplySource -> {
                sourceSettings.update(currentState().source, currentState().sourceBaseUrl)
                dispatch(SearchIntent.SourceLoaded(sourceSettings.source(), sourceSettings.baseUrl()))
            }

            is SearchIntent.LoadHistory ->
                dispatch(SearchIntent.HistoryLoaded(historyRepository.history()))

            is SearchIntent.ClearHistory -> {
                historyRepository.clear()
                dispatch(SearchIntent.HistoryLoaded(emptyList()))
            }

            is SearchIntent.SongClicked -> startPlayback(intent)

            else -> Unit
        }
    }

    private suspend fun runSearch(page: Int, keyword: String) {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return

        searchMusic(trimmed, page, PAGE_SIZE)
            .onSuccess { songs ->
                dispatch(
                    SearchIntent.ResultArrived(
                        songs = songs,
                        page = page,
                        hasMore = songs.size >= PAGE_SIZE,
                    ),
                )
                if (page == 1) {
                    if (songs.isEmpty()) {
                        sendEffect(SearchEffect.ShowMessage("没有找到结果"))
                    } else {
                        historyRepository.add(trimmed)
                        dispatch(SearchIntent.HistoryLoaded(historyRepository.history()))
                    }
                }
            }
            .onFailure { error ->
                dispatch(SearchIntent.Failed(error.message ?: "搜索失败"))
                if (page == 1) sendEffect(SearchEffect.ShowMessage(error.message ?: "搜索失败"))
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

    private companion object {
        const val PAGE_SIZE = 6
    }
}
