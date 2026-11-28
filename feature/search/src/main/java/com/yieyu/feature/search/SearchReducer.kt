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
                current.copy(
                    isSearching = true,
                    hasSearched = true,
                    page = 1,
                    songs = emptyList(),
                    canLoadMore = false,
                    error = null,
                )
            }

        is SearchIntent.LoadMore ->
            if (current.isSearching || current.isLoadingMore || !current.canLoadMore) {
                current
            } else {
                current.copy(isLoadingMore = true)
            }

        is SearchIntent.Retry ->
            if (current.keyword.isBlank()) current else current.copy(isSearching = true, error = null)

        is SearchIntent.ResultArrived -> {
            val merged = if (intent.page <= 1) {
                intent.songs
            } else {
                (current.songs + intent.songs).distinctBy { it.id }
            }
            current.copy(
                isSearching = false,
                isLoadingMore = false,
                hasSearched = true,
                songs = merged,
                page = intent.page,
                canLoadMore = intent.hasMore,
                error = null,
            )
        }

        is SearchIntent.Failed -> current.copy(
            isSearching = false,
            isLoadingMore = false,
            error = intent.message,
        )

        is SearchIntent.HistoryLoaded -> current.copy(history = intent.items)

        is SearchIntent.HistoryClicked -> current.copy(keyword = intent.keyword)

        is SearchIntent.ClearHistory -> current.copy(history = emptyList())

        is SearchIntent.LoadHistory -> current

        is SearchIntent.LoadSource -> current

        is SearchIntent.OpenSourceDialog -> current.copy(showSourceDialog = true)

        is SearchIntent.DismissSourceDialog -> current.copy(showSourceDialog = false)

        is SearchIntent.SourceLoaded -> current.copy(
            source = intent.source,
            sourceBaseUrl = intent.baseUrl,
        )

        is SearchIntent.SourceChanged -> current.copy(source = intent.source)

        is SearchIntent.BaseUrlChanged -> current.copy(sourceBaseUrl = intent.value)

        is SearchIntent.ApplySource -> current.copy(
            showSourceDialog = false,
            songs = emptyList(),
            hasSearched = false,
            page = 0,
            canLoadMore = false,
            error = null,
        )

        is SearchIntent.SongClicked -> current.copy(nowPlaying = intent.song, isPlaying = true)
    }
}
