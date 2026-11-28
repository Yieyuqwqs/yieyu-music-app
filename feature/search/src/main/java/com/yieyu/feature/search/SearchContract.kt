package com.yieyu.feature.search

import com.yieyu.core.domain.model.Song
import com.yieyu.core.mvi.MviEffect
import com.yieyu.core.mvi.MviIntent
import com.yieyu.core.mvi.UiState

/** 单一 UiState：搜索页所有渲染信息都从这里来 */
data class SearchUiState(
    val keyword: String = "",
    val isSearching: Boolean = false,
    val hasSearched: Boolean = false,
    val songs: List<Song> = emptyList(),
    val nowPlaying: Song? = null,
    val isPlaying: Boolean = false,
) : UiState

sealed interface SearchIntent : MviIntent {
    data class KeywordChanged(val value: String) : SearchIntent
    data object Submit : SearchIntent
    data class SongClicked(val song: Song, val index: Int) : SearchIntent
    data class ResultArrived(val songs: List<Song>) : SearchIntent
    data object Failed : SearchIntent
}

sealed interface SearchEffect : MviEffect {
    data class ShowMessage(val text: String) : SearchEffect
}
