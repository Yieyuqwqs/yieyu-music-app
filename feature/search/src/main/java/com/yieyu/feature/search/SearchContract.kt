package com.yieyu.feature.search

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicSource
import com.yieyu.core.mvi.MviEffect
import com.yieyu.core.mvi.MviIntent
import com.yieyu.core.mvi.UiState

/** 单一 UiState：搜索页所有渲染信息都从这里来 */
data class SearchUiState(
    val keyword: String = "",
    val isSearching: Boolean = false,
    val isLoadingMore: Boolean = false,
    val hasSearched: Boolean = false,
    val songs: List<Song> = emptyList(),
    val page: Int = 0,
    val canLoadMore: Boolean = false,
    val error: String? = null,
    val history: List<String> = emptyList(),
    val nowPlaying: Song? = null,
    val isPlaying: Boolean = false,
    /** 音乐来源与地址 */
    val source: MusicSource = MusicSource.MOCK,
    val sourceBaseUrl: String = "",
    val showSourceDialog: Boolean = false,
) : UiState {

    val showHistory: Boolean get() = history.isNotEmpty() && songs.isEmpty()
    val showEmpty: Boolean get() = hasSearched && songs.isEmpty() && !isSearching && error == null
}

sealed interface SearchIntent : MviIntent {
    data class KeywordChanged(val value: String) : SearchIntent
    data object Submit : SearchIntent
    data object LoadMore : SearchIntent
    data object Retry : SearchIntent
    data class SongClicked(val song: Song, val index: Int) : SearchIntent
    data class ResultArrived(
        val songs: List<Song>,
        val page: Int,
        val hasMore: Boolean,
    ) : SearchIntent
    data class Failed(val message: String) : SearchIntent
    data class HistoryLoaded(val items: List<String>) : SearchIntent
    data class HistoryClicked(val keyword: String) : SearchIntent
    data object ClearHistory : SearchIntent
    data object LoadHistory : SearchIntent
    data object LoadSource : SearchIntent
    data object OpenSourceDialog : SearchIntent
    data object DismissSourceDialog : SearchIntent
    data class SourceLoaded(val source: MusicSource, val baseUrl: String) : SearchIntent
    data class SourceChanged(val source: MusicSource) : SearchIntent
    data class BaseUrlChanged(val value: String) : SearchIntent
    data object ApplySource : SearchIntent
}

sealed interface SearchEffect : MviEffect {
    data class ShowMessage(val text: String) : SearchEffect
}
