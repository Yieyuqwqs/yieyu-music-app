package com.yieyu.feature.search

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchReducerTest {

    private val initial = SearchUiState()

    @Test
    fun keywordChanged_updatesKeyword() {
        val next = reduce(initial, SearchIntent.KeywordChanged("夜航"))
        assertEquals("夜航", next.keyword)
    }

    @Test
    fun submit_withBlankKeyword_isIgnored() {
        val next = reduce(initial.copy(keyword = "   "), SearchIntent.Submit)
        assertFalse(next.isSearching)
        assertFalse(next.hasSearched)
    }

    @Test
    fun submit_resetsPagingAndClearsError() {
        val state = initial.copy(keyword = "夜", songs = listOf(song("1")), error = "boom", page = 2)
        val next = reduce(state, SearchIntent.Submit)
        assertTrue(next.isSearching)
        assertTrue(next.hasSearched)
        assertEquals(1, next.page)
        assertTrue(next.songs.isEmpty())
        assertNull(next.error)
    }

    @Test
    fun submit_whileSearching_isIgnored() {
        val loading = initial.copy(keyword = "夜", isSearching = true)
        assertTrue(reduce(loading, SearchIntent.Submit).isSearching)
    }

    @Test
    fun resultArrived_firstPage_replacesList() {
        val state = initial.copy(isSearching = true, songs = listOf(song("old")))
        val next = reduce(state, SearchIntent.ResultArrived(listOf(song("1"), song("2")), 1, true))
        assertEquals(listOf("1", "2"), next.songs.map { it.id })
        assertTrue(next.canLoadMore)
        assertFalse(next.isSearching)
    }

    @Test
    fun resultArrived_secondPage_appendsAndDedupes() {
        val state = initial.copy(songs = listOf(song("1"), song("2")), page = 1, canLoadMore = true)
        val next = reduce(
            state,
            SearchIntent.ResultArrived(listOf(song("2"), song("3")), page = 2, hasMore = false),
        )
        assertEquals(listOf("1", "2", "3"), next.songs.map { it.id })
        assertFalse(next.canLoadMore)
        assertEquals(2, next.page)
    }

    @Test
    fun loadMore_ignored_whenNothingMore() {
        val state = initial.copy(songs = listOf(song("1")), canLoadMore = false)
        assertFalse(reduce(state, SearchIntent.LoadMore).isLoadingMore)
    }

    @Test
    fun loadMore_setsLoadingMore() {
        val state = initial.copy(songs = listOf(song("1")), canLoadMore = true)
        assertTrue(reduce(state, SearchIntent.LoadMore).isLoadingMore)
    }

    @Test
    fun failed_setsErrorAndStopsLoading() {
        val state = initial.copy(isSearching = true, isLoadingMore = true)
        val next = reduce(state, SearchIntent.Failed("网络错误"))
        assertEquals("网络错误", next.error)
        assertFalse(next.isSearching)
        assertFalse(next.isLoadingMore)
    }

    @Test
    fun retry_needsKeyword() {
        assertFalse(reduce(initial, SearchIntent.Retry).isSearching)
        assertTrue(reduce(initial.copy(keyword = "夜"), SearchIntent.Retry).isSearching)
    }

    @Test
    fun historyLoaded_andClicked() {
        val loaded = reduce(initial, SearchIntent.HistoryLoaded(listOf("夜", "海")))
        assertEquals(listOf("夜", "海"), loaded.history)

        val clicked = reduce(loaded, SearchIntent.HistoryClicked("海"))
        assertEquals("海", clicked.keyword)
    }

    @Test
    fun clearHistory_emptiesList() {
        val state = initial.copy(history = listOf("夜"))
        assertTrue(reduce(state, SearchIntent.ClearHistory).history.isEmpty())
    }

    @Test
    fun showHistory_onlyWhenNoResults() {
        val withHistory = initial.copy(history = listOf("夜"))
        assertTrue(withHistory.showHistory)
        assertFalse(withHistory.copy(songs = listOf(song("1"))).showHistory)
    }

    @Test
    fun songClicked_marksPlaying() {
        val song = song("1")
        val next = reduce(initial, SearchIntent.SongClicked(song, 0))
        assertEquals(song, next.nowPlaying)
        assertTrue(next.isPlaying)
    }

    @Test
    fun sourceChanged_andApplied_clearsResults() {
        val opened = reduce(initial, SearchIntent.OpenSourceDialog)
        assertTrue(opened.showSourceDialog)

        val switched = reduce(opened, SearchIntent.SourceChanged(MusicSource.NETEASE))
        assertEquals(MusicSource.NETEASE, switched.source)

        val withResults = switched.copy(songs = listOf(song("1")), hasSearched = true)
        val applied = reduce(withResults, SearchIntent.ApplySource)
        assertFalse(applied.showSourceDialog)
        assertTrue(applied.songs.isEmpty())
        assertFalse(applied.hasSearched)
    }

    @Test
    fun sourceLoaded_fillsUrl() {
        val next = reduce(initial, SearchIntent.SourceLoaded(MusicSource.NETEASE, "https://api.example.com/"))
        assertEquals(MusicSource.NETEASE, next.source)
        assertEquals("https://api.example.com/", next.sourceBaseUrl)
    }

    private fun reduce(state: SearchUiState, intent: SearchIntent) = SearchReducer.reduce(state, intent)

    private fun song(id: String) = Song(id = id, title = "title-$id", artist = "artist")
}
