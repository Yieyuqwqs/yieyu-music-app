package com.yieyu.feature.search

import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.domain.repository.SearchHistoryRepository
import com.yieyu.core.domain.usecase.SearchMusicUseCase
import com.yieyu.core.domain.usecase.GetSuggestionsUseCase
import com.yieyu.core.mvi.MviViewModel
import com.yieyu.core.mvi.Reducer
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@HiltViewModel
class SearchViewModel @Inject constructor(
    private val searchMusic: SearchMusicUseCase,
    private val historyRepository: SearchHistoryRepository,
    private val sourceSettings: MusicSourceSettings,
    private val getSuggestions: GetSuggestionsUseCase,
    private val player: MusicPlayer,
) : MviViewModel<SearchUiState, SearchIntent, SearchEffect>(SearchUiState()) {

    override val reducer: Reducer<SearchUiState, SearchIntent> = SearchReducer

    init {
        viewModelScope.launch {
            player.state.collect { playback ->
                reduce {
                    it.copy(nowPlaying = playback.currentSong, isPlaying = playback.isPlaying)
                }
            }
        }
        dispatch(SearchIntent.LoadHistory)
        dispatch(SearchIntent.LoadPlatform)
    }

    override suspend fun process(intent: SearchIntent) {
        loadSuggestionsIfNeeded(intent)
        when (intent) {
            is SearchIntent.Submit -> runSearch(page = 1, keyword = currentState().keyword)

            is SearchIntent.Retry -> runSearch(page = 1, keyword = currentState().keyword)

            is SearchIntent.LoadMore -> runSearch(
                page = currentState().page + 1,
                keyword = currentState().keyword,
            )

            is SearchIntent.HistoryClicked -> runSearch(page = 1, keyword = intent.keyword)

            SearchIntent.LoadPlatform ->
                dispatch(SearchIntent.PlatformLoaded(sourceSettings.platform()))

            is SearchIntent.ApplyPlatform -> {
                sourceSettings.update(currentState().platform)
                dispatch(SearchIntent.PlatformLoaded(sourceSettings.platform()))
                sendEffect(SearchEffect.ShowMessage("已切换到${currentState().platform.label}"))
                // 换源后立刻用新平台重搜：否则用户切了平台还看着上一份（或空白）结果
                if (currentState().keyword.isNotBlank()) dispatch(SearchIntent.Submit)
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

    private fun loadSuggestionsIfNeeded(intent: SearchIntent) {
        if (intent !is SearchIntent.KeywordChanged) return
        suggestionJob?.cancel()
        val keyword = intent.value.trim()
        if (keyword.length < 2) {
            dispatch(SearchIntent.SuggestionsLoaded(emptyList()))
            return
        }
        suggestionJob = viewModelScope.launch {
            delay(SUGGEST_DEBOUNCE_MS)
            dispatch(SearchIntent.SuggestionsLoaded(getSuggestions(keyword)))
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

    private var suggestionJob: Job? = null

    private companion object {
        const val PAGE_SIZE = 6
        const val SUGGEST_DEBOUNCE_MS = 260L
    }
}
