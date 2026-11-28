package com.yieyu.feature.search

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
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
    val platform: MusicPlatform = MusicPlatform.NETEASE,
    val showPlatformDialog: Boolean = false,
    /** 搜索联想 */
    val suggestions: List<String> = emptyList(),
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
    data object LoadPlatform : SearchIntent
    data object OpenPlatformDialog : SearchIntent
    data object DismissPlatformDialog : SearchIntent
    data class PlatformLoaded(val platform: MusicPlatform) : SearchIntent
    data class PlatformChanged(val platform: MusicPlatform) : SearchIntent
    data object ApplyPlatform : SearchIntent
    data class SuggestionsLoaded(val items: List<String>) : SearchIntent
}

sealed interface SearchEffect : MviEffect {
    data class ShowMessage(val text: String) : SearchEffect
}
