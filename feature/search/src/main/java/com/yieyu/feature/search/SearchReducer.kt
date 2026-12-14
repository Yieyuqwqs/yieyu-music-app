package com.yieyu.feature.search

import com.yieyu.core.domain.model.SearchKind
import com.yieyu.core.domain.model.Song
import com.yieyu.core.mvi.Reducer

/** 纯函数：不发请求、不碰播放器 */
internal object SearchReducer : Reducer<SearchUiState, SearchIntent> {

    /** 输入上限：粘贴 MB 级文本不该把状态和联想请求一起拖垮 */
    private const val MAX_KEYWORD_LENGTH = 100

    override fun reduce(current: SearchUiState, intent: SearchIntent): SearchUiState = when (intent) {
        is SearchIntent.KeywordChanged -> {
            val value = intent.value.take(MAX_KEYWORD_LENGTH)
            when {
                // 改回结果对应的词（或只改了空格）：结果重新有效，取消置灰。
                // 分页状态一直保留着，加载更多也能接着用。
                current.searchedKeyword.isNotEmpty() &&
                    value.trim() == current.searchedKeyword ->
                    current.copy(keyword = value, isStale = false)

                // 清空关键词才清屏：结果/分页/联想全部清掉，回到历史/提示态。
                // × 清除按钮走的就是这条，一次主动清除不算闪烁。
                value.isBlank() -> current.copy(
                    keyword = value,
                    searchedKeyword = "",
                    isStale = false,
                    requestId = current.requestId + 1,
                    isSearching = false,
                    isLoadingMore = false,
                    hasSearched = false,
                    songs = emptyList(),
                    catalogEntries = emptyList(),
                    page = 0,
                    canLoadMore = false,
                    loadMoreFailed = false,
                    error = null,
                    suggestions = emptyList(),
                )

                // 改了词：旧结果保留置灰（isStale），不清屏、不闪烁；
                // 在途请求代次作废，慢的旧结果回来会被丢弃。
                // searchedKeyword 保留旧词（结果的归属），分页状态保留但
                // LoadMore 被 isStale 挡住，不会拿新词拼旧列表；
                // hasSearched 置 false，联想重新可用。
                else -> current.copy(
                    keyword = value,
                    isStale = current.songs.isNotEmpty() ||
                        current.catalogEntries.isNotEmpty(),
                    requestId = current.requestId + 1,
                    isSearching = false,
                    isLoadingMore = false,
                    hasSearched = false,
                    error = null,
                    suggestions = emptyList(),
                )
            }
        }

        is SearchIntent.Submit ->
            if (current.keyword.isBlank() || current.isSearching) {
                current
            } else {
                current.startSearch(current.keyword.trim())
            }

        is SearchIntent.Retry ->
            if (current.keyword.isBlank() || current.isSearching || current.isLoadingMore) {
                current
            } else {
                current.startSearch(current.keyword.trim())
            }

        is SearchIntent.HistoryClicked -> {
            val keyword = intent.keyword.trim().take(MAX_KEYWORD_LENGTH)
            if (keyword.isEmpty()) {
                current
            } else {
                // 历史词/联想词点击就是一次完整搜索：置 isSearching 并开新代次，
                // 否则连点会并发多搜、旧结果覆盖新结果
                current.copy(keyword = keyword).startSearch(keyword)
            }
        }

        is SearchIntent.LoadMore ->
            if (current.isSearching || current.isLoadingMore || !current.canLoadMore ||
                current.loadMoreFailed || current.isStale
            ) {
                current
            } else {
                current.copy(isLoadingMore = true, error = null)
            }

        is SearchIntent.LoadMoreRetry ->
            if (current.isSearching || current.isLoadingMore || !current.loadMoreFailed ||
                current.isStale
            ) {
                current
            } else {
                current.copy(isLoadingMore = true, loadMoreFailed = false, error = null)
            }

        is SearchIntent.ResultArrived -> {
            if (intent.requestId != current.requestId ||
                intent.keyword != current.searchedKeyword ||
                intent.platform != current.platform
            ) {
                // 过期结果：丢弃，且不动 isSearching——那是新请求的状态
                current
            } else {
                val (merged, added) = mergePage(
                    current.songs, intent.songs, intent.page,
                ) { it.identityKey() }
                current.copy(
                    isSearching = false,
                    isLoadingMore = false,
                    isStale = false,
                    hasSearched = true,
                    songs = merged,
                    // 与目录结果互斥：旧目录不残留挡新歌曲
                    catalogEntries = emptyList(),
                    page = intent.page,
                    // 整页都是重复歌时再翻也只是重复，停掉自动加载
                    canLoadMore = intent.hasMore && added > 0,
                    loadMoreFailed = false,
                    error = null,
                )
            }
        }

        is SearchIntent.KindChanged -> {
            val keyword = current.keyword.trim()
            when {
                intent.kind == current.kind -> current
                intent.kind !in current.supportedKinds -> current
                keyword.isEmpty() -> current.copy(
                    kind = intent.kind,
                    catalogEntries = emptyList(),
                    songs = emptyList(),
                    hasSearched = false,
                    page = 0,
                    canLoadMore = false,
                    loadMoreFailed = false,
                    isStale = false,
                    error = null,
                )
                // 切类型先清旧类结果再搜：旧 songs 留着会挡住目录
                // 结果（渲染按 kind 分发也救不了状态里的残留分页）
                else -> current.copy(
                    kind = intent.kind,
                    songs = emptyList(),
                    catalogEntries = emptyList(),
                    page = 0,
                    canLoadMore = false,
                    loadMoreFailed = false,
                    isStale = false,
                ).startSearch(keyword)
            }
        }

        is SearchIntent.CatalogResultArrived -> {
            if (intent.requestId != current.requestId ||
                intent.keyword != current.searchedKeyword ||
                intent.platform != current.platform ||
                intent.kind != current.kind
            ) {
                current
            } else {
                val (merged, added) = mergePage(
                    current.catalogEntries, intent.entries, intent.page,
                ) { it.id }
                current.copy(
                    isSearching = false,
                    isLoadingMore = false,
                    isStale = false,
                    hasSearched = true,
                    catalogEntries = merged,
                    // 与歌曲结果互斥：旧 songs 不残留挡目录
                    songs = emptyList(),
                    page = intent.page,
                    canLoadMore = intent.hasMore && added > 0,
                    loadMoreFailed = false,
                    error = null,
                )
            }
        }

        is SearchIntent.Failed -> {
            if (intent.requestId != current.requestId) {
                current
            } else if (intent.page > 1) {
                // 加载更多失败：保留已有列表，关掉自动加载，页脚给手动重试
                current.copy(
                    isSearching = false,
                    isLoadingMore = false,
                    canLoadMore = false,
                    loadMoreFailed = true,
                    error = intent.message,
                )
            } else {
                // 首屏失败：旧结果继续置灰留着（isStale 不动），错误行给重试，
                // 不把用户打回空白页
                current.copy(
                    isSearching = false,
                    isLoadingMore = false,
                    error = intent.message,
                )
            }
        }

        is SearchIntent.HistoryLoaded -> current.copy(history = intent.items.distinct())

        is SearchIntent.ClearHistory -> current.copy(history = emptyList())

        is SearchIntent.LoadHistory -> current

        is SearchIntent.LoadHotKeywords -> current

        is SearchIntent.HotKeywordsLoaded ->
            current.copy(hotKeywords = intent.items.distinct().take(20))

        is SearchIntent.LoadPlatform -> current

        is SearchIntent.OpenPlatformDialog -> current.copy(showPlatformDialog = true)

        is SearchIntent.DismissPlatformDialog -> current.copy(showPlatformDialog = false)

        is SearchIntent.PlatformLoaded ->
            if (intent.platform == current.platform &&
                intent.supportedKinds == current.supportedKinds
            ) {
                current
            } else if (current.isSearching || current.isLoadingMore || current.hasSearched) {
                // 启动时平台还没读回来用户就搜了：旧平台的结果/在途请求作废，
                // 否则结果会被平台校验丢弃、isSearching 永远不清。
                // 这条不自动重搜，留着置灰结果反而误导，所以整份清掉。
                current.copy(
                    platform = intent.platform,
                    supportedKinds = intent.supportedKinds,
                    kind = current.kind.takeIf { it in intent.supportedKinds }
                        ?: SearchKind.SONG,
                    searchedKeyword = "",
                    isStale = false,
                    requestId = current.requestId + 1,
                    isSearching = false,
                    isLoadingMore = false,
                    hasSearched = false,
                    songs = emptyList(),
                    catalogEntries = emptyList(),
                    page = 0,
                    canLoadMore = false,
                    loadMoreFailed = false,
                    error = null,
                )
            } else {
                current.copy(
                    platform = intent.platform,
                    supportedKinds = intent.supportedKinds,
                    kind = current.kind.takeIf { it in intent.supportedKinds }
                        ?: SearchKind.SONG,
                )
            }

        is SearchIntent.SuggestionsLoaded ->
            if (intent.keyword != current.keyword.trim() ||
                current.isSearching || current.hasSearched
            ) {
                current
            } else {
                current.copy(suggestions = intent.items.distinct())
            }

        is SearchIntent.PlatformChanged -> current.copy(platform = intent.platform)

        is SearchIntent.ApplyPlatform ->
            if (current.keyword.isBlank()) {
                // 没关键词就不会自动重搜，旧平台结果留着只会误导，清掉
                current.copy(
                    showPlatformDialog = false,
                    searchedKeyword = "",
                    isStale = false,
                    requestId = current.requestId + 1,
                    isSearching = false,
                    isLoadingMore = false,
                    songs = emptyList(),
                    catalogEntries = emptyList(),
                    hasSearched = false,
                    page = 0,
                    canLoadMore = false,
                    loadMoreFailed = false,
                    error = null,
                    suggestions = emptyList(),
                )
            } else {
                // 有关键词：ViewModel 紧接着用新平台重搜，旧结果先置灰留着，
                // 不清屏转圈。searchedKeyword 保留旧词标记结果归属，
                // 重搜的 Submit 会把它换成当前词并开新代次。
                current.copy(
                    showPlatformDialog = false,
                    isStale = current.songs.isNotEmpty() ||
                        current.catalogEntries.isNotEmpty(),
                    requestId = current.requestId + 1,
                    isSearching = false,
                    isLoadingMore = false,
                    hasSearched = false,
                    error = null,
                    suggestions = emptyList(),
                )
            }

        is SearchIntent.SongClicked -> {
            val sameSong = current.nowPlaying?.identityKey() == intent.song.identityKey()
            if (sameSong) {
                // 点当前曲是 toggle（播放器侧已改）：别乐观置 isPlaying=true，
                // 否则暂停时高亮先闪一下再被播放状态纠正回来
                current.copy(nowPlaying = intent.song)
            } else {
                current.copy(nowPlaying = intent.song, isPlaying = true, playWhenReady = true)
            }
        }

        // 歌曲操作菜单：副作用在 ViewModel，这里不改状态
        is SearchIntent.PlayNext -> current
        is SearchIntent.Enqueue -> current
        is SearchIntent.ToggleFavorite -> current
        is SearchIntent.DownloadSong -> current
        is SearchIntent.PlayPart -> current
        is SearchIntent.PlayCrossSource -> current
        is SearchIntent.RefreshFavorites -> current
        is SearchIntent.FavoritesLoaded -> current.copy(favoriteKeys = intent.keys)
    }

    private fun SearchUiState.startSearch(keyword: String): SearchUiState = copy(
        searchedKeyword = keyword,
        // 旧结果保留置灰等新结果替换，不先清列表转圈；
        // 重搜同一个词且结果本来有效时不置灰
        isStale = (songs.isNotEmpty() || catalogEntries.isNotEmpty()) &&
            (isStale || searchedKeyword != keyword),
        requestId = requestId + 1,
        isSearching = true,
        isLoadingMore = false,
        hasSearched = true,
        page = 1,
        canLoadMore = false,
        loadMoreFailed = false,
        error = null,
        suggestions = emptyList(),
    )

    /**
     * 分页合并（歌曲/目录共用）：首屏只留新页，翻页拼旧列表后按
     * 身份键去重；added 是合并后净增条数（整页重复时为 0，
     * 调用方据此停自动加载）。
     */
    private fun <T, K> mergePage(
        current: List<T>,
        incoming: List<T>,
        page: Int,
        key: (T) -> K,
    ): Pair<List<T>, Int> {
        val kept = current.filter { page > 1 }
        val merged = (kept + incoming).distinctBy(key)
        return merged to merged.size - kept.size
    }

    /** 同一首歌的身份是「平台 + id」，只按 id 会把跨平台同 id 的歌误去重 */
    private fun Song.identityKey(): String = "${source.name}:$id"
}
