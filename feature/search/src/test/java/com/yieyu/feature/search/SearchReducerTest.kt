package com.yieyu.feature.search

import com.yieyu.core.domain.model.AlbumSummary
import com.yieyu.core.domain.model.CatalogEntry
import com.yieyu.core.domain.model.SearchKind
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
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
    fun keywordChanged_capsLength() {
        val next = reduce(initial, SearchIntent.KeywordChanged("夜".repeat(500)))
        assertEquals(100, next.keyword.length)
    }

    @Test
    fun keywordChanged_afterSearch_keepsStaleResults() {
        val searched = searchingState(keyword = "夜航").copy(
            isSearching = false,
            songs = listOf(song("1")),
            page = 2,
            canLoadMore = true,
            error = "boom",
        )
        val next = reduce(searched, SearchIntent.KeywordChanged("海"))
        assertEquals("海", next.keyword)
        // 旧结果保留置灰不清屏，结果归属仍是旧词
        assertEquals("夜航", next.searchedKeyword)
        assertTrue(next.isStale)
        assertEquals(listOf("1"), next.songs.map { it.id })
        assertEquals(2, next.page)
        assertTrue(next.requestId > searched.requestId)
        assertFalse(next.hasSearched)
        assertNull(next.error)
        // 置灰期间加载更多被挡住，不会拿新词拼旧列表
        assertFalse(reduce(next, SearchIntent.LoadMore).isLoadingMore)
        // 改词后联想重新可用，不再被 hasSearched 永久挡住
        val withSuggestions = reduce(next, SearchIntent.SuggestionsLoaded(listOf("海阔天空"), "海"))
        assertEquals(listOf("海阔天空"), withSuggestions.suggestions)
        // 改回原词：结果重新有效，取消置灰，分页接着用
        val back = reduce(next, SearchIntent.KeywordChanged("夜航"))
        assertFalse(back.isStale)
        assertTrue(reduce(back, SearchIntent.LoadMore).isLoadingMore)
    }

    @Test
    fun keywordCleared_clearsResults() {
        val searched = searchingState(keyword = "夜航").copy(
            isSearching = false,
            songs = listOf(song("1")),
            page = 2,
            canLoadMore = true,
        )
        val next = reduce(searched, SearchIntent.KeywordChanged(""))
        assertEquals("", next.keyword)
        assertEquals("", next.searchedKeyword)
        assertFalse(next.isStale)
        assertTrue(next.songs.isEmpty())
        assertEquals(0, next.page)
        assertFalse(next.canLoadMore)
        assertFalse(next.hasSearched)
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
        assertEquals("夜", next.searchedKeyword)
        assertEquals(1, next.page)
        // 新搜索不先清列表：旧结果置灰保留，新结果到再替换
        assertEquals(listOf("1"), next.songs.map { it.id })
        assertTrue(next.isStale)
        assertNull(next.error)
        // 新结果到达后取消置灰并整表替换
        val arrived = reduce(next, result(next, listOf(song("2")), page = 1, hasMore = false))
        assertFalse(arrived.isStale)
        assertEquals(listOf("2"), arrived.songs.map { it.id })
    }

    @Test
    fun songClicked_sameSong_doesNotOptimisticallyPlay() {
        // 点当前曲是 toggle：暂停态点它不该先闪成播放中
        val paused = initial.copy(nowPlaying = song("1"), isPlaying = false, playWhenReady = false)
        val next = reduce(paused, SearchIntent.SongClicked(song("1"), 0))
        assertFalse(next.isPlaying)
        assertFalse(next.playWhenReady)
    }

    @Test
    fun submit_whileSearching_isIgnored() {
        val loading = searchingState(keyword = "夜")
        val next = reduce(loading, SearchIntent.Submit)
        assertTrue(next.isSearching)
        // 代次不变 = ViewModel 不会再发一次请求
        assertEquals(loading.requestId, next.requestId)
    }

    @Test
    fun resultArrived_firstPage_replacesListAndDedupes() {
        val state = searchingState(keyword = "夜").copy(songs = listOf(song("old")))
        val next = reduce(
            state,
            result(state, listOf(song("1"), song("1"), song("2")), page = 1, hasMore = true),
        )
        assertEquals(listOf("1", "2"), next.songs.map { it.id })
        assertTrue(next.canLoadMore)
        assertFalse(next.isSearching)
    }

    @Test
    fun resultArrived_sameIdDifferentPlatform_keepsBoth() {
        val state = searchingState(keyword = "夜")
        val next = reduce(
            state,
            result(
                state,
                listOf(song("1"), song("1", MusicPlatform.QQ)),
                page = 1,
                hasMore = false,
            ),
        )
        assertEquals(2, next.songs.size)
    }

    @Test
    fun resultArrived_staleRequest_isDropped() {
        val state = searchingState(keyword = "新词")
        val stale = SearchIntent.ResultArrived(
            songs = listOf(song("old")),
            page = 1,
            hasMore = false,
            requestId = state.requestId - 1,
            keyword = "旧词",
            platform = state.platform,
        )
        val next = reduce(state, stale)
        assertTrue(next.songs.isEmpty())
        // 新请求的 isSearching 不被旧结果清掉
        assertTrue(next.isSearching)
    }

    @Test
    fun resultArrived_secondPage_appendsAndDedupes() {
        val state = searchingState(keyword = "夜").copy(
            isSearching = false,
            songs = listOf(song("1"), song("2")),
            page = 1,
            canLoadMore = true,
            isLoadingMore = true,
        )
        val next = reduce(
            state,
            result(state, listOf(song("2"), song("3")), page = 2, hasMore = false),
        )
        assertEquals(listOf("1", "2", "3"), next.songs.map { it.id })
        assertFalse(next.canLoadMore)
        assertEquals(2, next.page)
    }

    @Test
    fun resultArrived_secondPageAllDuplicates_stopsLoadMore() {
        val state = searchingState(keyword = "夜").copy(
            isSearching = false,
            songs = listOf(song("1"), song("2")),
            page = 1,
            canLoadMore = true,
            isLoadingMore = true,
        )
        val next = reduce(
            state,
            result(state, listOf(song("1"), song("2")), page = 2, hasMore = true),
        )
        assertFalse(next.canLoadMore)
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
    fun failed_firstPage_setsErrorAndStopsLoading() {
        val state = searchingState(keyword = "夜")
        val next = reduce(state, SearchIntent.Failed("网络错误", state.requestId, page = 1))
        assertEquals("网络错误", next.error)
        assertFalse(next.isSearching)
        assertFalse(next.isLoadingMore)
    }

    @Test
    fun failed_loadMore_keepsListAndNeedsManualRetry() {
        val state = searchingState(keyword = "夜").copy(
            isSearching = false,
            songs = listOf(song("1")),
            page = 1,
            canLoadMore = true,
            isLoadingMore = true,
        )
        val failed = reduce(state, SearchIntent.Failed("网络错误", state.requestId, page = 2))
        assertEquals(listOf("1"), failed.songs.map { it.id })
        assertFalse(failed.canLoadMore)
        assertTrue(failed.loadMoreFailed)
        // 自动 LoadMore 在失败态被拒绝，只有手动重试能再发
        assertFalse(reduce(failed, SearchIntent.LoadMore).isLoadingMore)
        val retrying = reduce(failed, SearchIntent.LoadMoreRetry)
        assertTrue(retrying.isLoadingMore)
        assertFalse(retrying.loadMoreFailed)
        assertNull(retrying.error)
    }

    @Test
    fun failed_staleRequest_isDropped() {
        val state = searchingState(keyword = "夜")
        val next = reduce(state, SearchIntent.Failed("旧错误", state.requestId - 1, page = 1))
        assertNull(next.error)
        assertTrue(next.isSearching)
    }

    @Test
    fun retry_needsKeywordAndNotSearching() {
        assertFalse(reduce(initial, SearchIntent.Retry).isSearching)
        assertTrue(reduce(initial.copy(keyword = "夜"), SearchIntent.Retry).isSearching)
        val searching = searchingState(keyword = "夜")
        assertEquals(searching.requestId, reduce(searching, SearchIntent.Retry).requestId)
    }

    @Test
    fun hotKeywordsLoaded_dedupesAndShowsOnlyWithoutResults() {
        val loaded = reduce(
            initial,
            SearchIntent.HotKeywordsLoaded(listOf("热歌", "新歌", "热歌")),
        )
        assertEquals(listOf("热歌", "新歌"), loaded.hotKeywords)
        assertTrue(loaded.showHotKeywords)
        assertTrue(!loaded.copy(songs = listOf(song("1"))).showHotKeywords)
    }

    @Test
    fun historyLoaded_andClicked_startsSearch() {
        val loaded = reduce(initial, SearchIntent.HistoryLoaded(listOf("夜", "海", "夜")))
        assertEquals(listOf("夜", "海"), loaded.history)

        val clicked = reduce(loaded, SearchIntent.HistoryClicked("海"))
        assertEquals("海", clicked.keyword)
        assertEquals("海", clicked.searchedKeyword)
        assertTrue(clicked.isSearching)
        assertTrue(clicked.requestId > loaded.requestId)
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
    fun suggestionsLoaded_staleKeyword_isDropped() {
        val state = initial.copy(keyword = "海阔")
        val next = reduce(state, SearchIntent.SuggestionsLoaded(listOf("夜航星"), "夜航"))
        assertTrue(next.suggestions.isEmpty())
    }

    @Test
    fun sourceChanged_andApplied_clearsResultsAndLoading() {
        val opened = reduce(initial, SearchIntent.OpenPlatformDialog)
        assertTrue(opened.showPlatformDialog)

        val switched = reduce(opened, SearchIntent.PlatformChanged(MusicPlatform.QQ))
        assertEquals(MusicPlatform.QQ, switched.platform)

        val withResults = switched.copy(
            songs = listOf(song("1")),
            hasSearched = true,
            isSearching = true,
            isLoadingMore = true,
        )
        val applied = reduce(withResults, SearchIntent.ApplyPlatform)
        assertFalse(applied.showPlatformDialog)
        assertTrue(applied.songs.isEmpty())
        assertFalse(applied.hasSearched)
        assertFalse(applied.isSearching)
        assertFalse(applied.isLoadingMore)
        assertTrue(applied.requestId > withResults.requestId)
    }

    @Test
    fun applyPlatform_withKeyword_keepsStaleResultsForResearch() {
        val state = searchingState(keyword = "夜").copy(
            isSearching = false,
            songs = listOf(song("1")),
        )
        val applied = reduce(state, SearchIntent.ApplyPlatform)
        assertFalse(applied.showPlatformDialog)
        assertEquals(listOf("1"), applied.songs.map { it.id })
        assertTrue(applied.isStale)
        assertFalse(applied.isSearching)
    }

    @Test
    fun platformLoaded_fillsSelection() {
        val next = reduce(initial, SearchIntent.PlatformLoaded(MusicPlatform.NETEASE))
        assertEquals(MusicPlatform.NETEASE, next.platform)
    }

    @Test
    fun platformLoaded_differentPlatformWhileSearching_invalidates() {
        val state = searchingState(keyword = "夜")
        val next = reduce(state, SearchIntent.PlatformLoaded(MusicPlatform.QQ))
        assertEquals(MusicPlatform.QQ, next.platform)
        assertFalse(next.isSearching)
        assertTrue(next.requestId > state.requestId)
    }

    private fun searchingState(keyword: String): SearchUiState =
        reduce(initial.copy(keyword = keyword), SearchIntent.Submit)


    @Test
    fun kindChanged_unsupportedKindIgnored() {
        val next = reduce(initial, SearchIntent.KindChanged(SearchKind.ALBUM))
        assertEquals(SearchKind.SONG, next.kind)
        assertFalse(next.isSearching)
    }

    @Test
    fun kindChanged_withKeywordStartsCatalogSearch() {
        val state = initial.copy(
            keyword = "周杰伦",
            supportedKinds = SearchKind.entries.toSet(),
        )
        val next = reduce(state, SearchIntent.KindChanged(SearchKind.ALBUM))
        assertEquals(SearchKind.ALBUM, next.kind)
        assertTrue(next.isSearching)
        assertEquals("周杰伦", next.searchedKeyword)
    }

    @Test
    fun catalogResultArrived_mergesAndDedups() {
        val state = initial.copy(
            keyword = "周杰伦",
            searchedKeyword = "周杰伦",
            kind = SearchKind.ALBUM,
            supportedKinds = SearchKind.entries.toSet(),
            isSearching = true,
            requestId = 7L,
        )
        val entry = CatalogEntry.Album(AlbumSummary(id = "18909", name = "Partners 拍档"))
        val first = reduce(
            state,
            SearchIntent.CatalogResultArrived(
                entries = listOf(entry),
                page = 1,
                hasMore = true,
                requestId = 7L,
                keyword = "周杰伦",
                platform = state.platform,
                kind = SearchKind.ALBUM,
            ),
        )
        assertEquals(1, first.catalogEntries.size)
        assertTrue(first.canLoadMore)
        val second = reduce(
            first.copy(isLoadingMore = true),
            SearchIntent.CatalogResultArrived(
                entries = listOf(entry),
                page = 2,
                hasMore = true,
                requestId = 7L,
                keyword = "周杰伦",
                platform = state.platform,
                kind = SearchKind.ALBUM,
            ),
        )
        assertEquals(1, second.catalogEntries.size)
        assertFalse(second.canLoadMore)
    }

    @Test
    fun catalogResultArrived_staleKindDropped() {
        val state = initial.copy(
            searchedKeyword = "周杰伦",
            kind = SearchKind.SONG,
            requestId = 3L,
        )
        val next = reduce(
            state,
            SearchIntent.CatalogResultArrived(
                entries = listOf(
                    CatalogEntry.Album(AlbumSummary(id = "1", name = "甲")),
                ),
                page = 1,
                hasMore = false,
                requestId = 3L,
                keyword = "周杰伦",
                platform = state.platform,
                kind = SearchKind.ALBUM,
            ),
        )
        assertTrue(next.catalogEntries.isEmpty())
    }

    @Test
    fun kindChanged_afterSongs_clearsOldSongsBeforeCatalogArrives() {
        val state = initial.copy(
            keyword = "周杰伦",
            searchedKeyword = "周杰伦",
            supportedKinds = SearchKind.entries.toSet(),
            songs = listOf(song("1"), song("2")),
            page = 2,
            canLoadMore = true,
            hasSearched = true,
        )
        val next = reduce(state, SearchIntent.KindChanged(SearchKind.ALBUM))
        assertEquals(SearchKind.ALBUM, next.kind)
        assertTrue(next.isSearching)
        // 旧 songs 立刻清掉：目录结果回来前不被旧列表挡住
        assertTrue(next.songs.isEmpty())
        assertTrue(next.catalogEntries.isEmpty())
        assertFalse(next.canLoadMore)
        val arrived = reduce(
            next,
            SearchIntent.CatalogResultArrived(
                entries = listOf(
                    CatalogEntry.Album(AlbumSummary(id = "18909", name = "叶惠美")),
                ),
                page = 1,
                hasMore = false,
                requestId = next.requestId,
                keyword = "周杰伦",
                platform = next.platform,
                kind = SearchKind.ALBUM,
            ),
        )
        assertEquals(1, arrived.catalogEntries.size)
        assertTrue(arrived.songs.isEmpty())
        // 切回歌曲：目录结果同样清掉，歌曲结果到达不带旧目录
        val back = reduce(arrived, SearchIntent.KindChanged(SearchKind.SONG))
        assertTrue(back.catalogEntries.isEmpty())
        assertTrue(back.songs.isEmpty())
    }

    private fun result(
        state: SearchUiState,
        songs: List<Song>,
        page: Int,
        hasMore: Boolean,
    ) = SearchIntent.ResultArrived(
        songs = songs,
        page = page,
        hasMore = hasMore,
        requestId = state.requestId,
        keyword = state.searchedKeyword,
        platform = state.platform,
    )

    private fun reduce(state: SearchUiState, intent: SearchIntent) = SearchReducer.reduce(state, intent)

    private fun song(id: String, source: MusicPlatform = MusicPlatform.NETEASE) =
        Song(id = id, title = "title-$id", artist = "artist", source = source)
}
