package com.yieyu.feature.search

import com.yieyu.core.mvi.Reducer

/** 纯函数：不发请求、不碰播放器 */
internal object SearchReducer : Reducer<SearchUiState, SearchIntent> {

    override fun reduce(current: SearchUiState, intent: SearchIntent): SearchUiState = when (intent) {
        is SearchIntent.KeywordChanged -> current.copy(keyword = intent.value)

        is SearchIntent.Submit ->
            if (current.keyword.isBlank() || current.isSearching) {
                current
            } else {
                current.copy(isSearching = true, hasSearched = true)
            }

        is SearchIntent.ResultArrived ->
            current.copy(isSearching = false, hasSearched = true, songs = intent.songs)

        is SearchIntent.Failed ->
            current.copy(isSearching = false, hasSearched = true)

        is SearchIntent.SongClicked ->
            current.copy(nowPlaying = intent.song, isPlaying = true)
    }
}
