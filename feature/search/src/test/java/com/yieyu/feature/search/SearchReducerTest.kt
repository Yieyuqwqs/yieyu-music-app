package com.yieyu.feature.search

import com.yieyu.core.domain.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchReducerTest {

    private val initial = SearchUiState()

    @Test
    fun keywordChanged_updatesKeyword() {
        val next = SearchReducer.reduce(initial, SearchIntent.KeywordChanged("夜航"))
        assertEquals("夜航", next.keyword)
    }

    @Test
    fun submit_withBlankKeyword_isIgnored() {
        val next = SearchReducer.reduce(initial.copy(keyword = "   "), SearchIntent.Submit)
        assertFalse(next.isSearching)
        assertFalse(next.hasSearched)
    }

    @Test
    fun submit_withKeyword_entersLoading() {
        val next = SearchReducer.reduce(initial.copy(keyword = "夜"), SearchIntent.Submit)
        assertTrue(next.isSearching)
        assertTrue(next.hasSearched)
    }

    @Test
    fun submit_whileSearching_isIgnored() {
        val loading = initial.copy(keyword = "夜", isSearching = true)
        val next = SearchReducer.reduce(loading, SearchIntent.Submit)
        assertTrue(next.isSearching)
    }

    @Test
    fun resultArrived_fillsSongsAndStopsLoading() {
        val next = SearchReducer.reduce(
            initial.copy(isSearching = true),
            SearchIntent.ResultArrived(listOf(song("1"), song("2"))),
        )
        assertFalse(next.isSearching)
        assertEquals(2, next.songs.size)
    }

    @Test
    fun failed_stopsLoading() {
        val next = SearchReducer.reduce(initial.copy(isSearching = true), SearchIntent.Failed)
        assertFalse(next.isSearching)
        assertTrue(next.hasSearched)
    }

    @Test
    fun songClicked_marksNowPlaying() {
        val song = song("1")
        val next = SearchReducer.reduce(initial, SearchIntent.SongClicked(song, 0))
        assertEquals(song, next.nowPlaying)
        assertTrue(next.isPlaying)
    }

    private fun song(id: String) = Song(id = id, title = "title-$id", artist = "artist")
}
