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

                // 改了词：旧结果保留置灰（isStale），不清屏、不闪烁；在途请求代次作废，慢的旧结果回来会被丢弃。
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
            current.gated(current.keyword.isNotBlank() && !current.isSearching) {
                it.startSearch(it.keyword.trim())
            }

        is SearchIntent.Retry ->
            current.gated(
                current.keyword.isNotBlank() && !current.isSearching && !current.isLoadingMore,
            ) { it.startSearch(it.keyword.trim()) }

        is SearchIntent.HistoryClicked -> {
            val keyword = intent.keyword.trim().take(MAX_KEYWORD_LENGTH)
            // 历史词/联想词点击就是一次完整搜索：置 isSearching 并开新代次，
            // 否则连点会并发多搜、旧结果覆盖新结果
            current.gated(keyword.isNotEmpty()) {
                it.copy(keyword = keyword).startSearch(keyword)
            }
        }

        is SearchIntent.LoadMore ->
            current.gated(
                !current.isSearching && !current.isLoadingMore && current.canLoadMore &&
                    !current.loadMoreFailed && !current.isStale,
            ) { it.copy(isLoadingMore = true, error = null) }

        is SearchIntent.LoadMoreRetry ->
            current.gated(
                !current.isSearching && !current.isLoadingMore && current.loadMoreFailed &&
                    !current.isStale,
            ) { it.copy(isLoadingMore = true, loadMoreFailed = false, error = null) }

        is SearchIntent.ResultArrived -> {
            // 过期结果：丢弃，且不动 isSearching——那是新请求的状态
            current.gated(
                intent.requestId == current.requestId &&
                    intent.keyword == current.searchedKeyword &&
                    intent.platform == current.platform,
            ) {
                val (merged, added) = mergePage(
                    intent.page, current.songs, intent.songs,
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
            current.gated(
                intent.requestId == current.requestId &&
                    intent.keyword == current.searchedKeyword &&
                    intent.platform == current.platform &&
                    intent.kind == current.kind,
            ) {
                val (merged, added) = mergePage(
                    intent.page, current.catalogEntries, intent.entries,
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

        is SearchIntent.Failed ->
            current.gated(intent.requestId == current.requestId) {
                // 加载更多失败（page>1）保留已有列表、关自动加载给手动重试；
                // 首屏失败旧结果继续置灰留着，不把用户打回空白页
                it.copy(
                    isSearching = false,
                    isLoadingMore = false,
                    canLoadMore = it.canLoadMore && intent.page <= 1,
                    loadMoreFailed = it.loadMoreFailed || intent.page > 1,
                    error = intent.message,
                )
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
            current.gated(
                intent.platform != current.platform ||
                    intent.supportedKinds != current.supportedKinds,
            ) { state ->
                val loaded = state.copy(
                    platform = intent.platform,
                    supportedKinds = intent.supportedKinds,
                    kind = state.kind.takeIf { it in intent.supportedKinds }
                        ?: SearchKind.SONG,
                )
                // 启动时平台还没读回来用户就搜了：旧平台的结果/在途请求作废，否则结果会被平台校验丢弃、
                // isSearching 永远不清。这条不自动重搜，留着置灰结果反而误导，所以整份清掉。
                loaded.takeIf {
                    state.isSearching || state.isLoadingMore || state.hasSearched
                }?.copy(
                    searchedKeyword = "",
                    isStale = false,
                    requestId = state.requestId + 1,
                    isSearching = false,
                    isLoadingMore = false,
                    hasSearched = false,
                    songs = emptyList(),
                    catalogEntries = emptyList(),
                    page = 0,
                    canLoadMore = false,
                    loadMoreFailed = false,
                    error = null,
                ) ?: loaded
            }

        is SearchIntent.SuggestionsLoaded ->
            current.gated(
                intent.keyword == current.keyword.trim() &&
                    !current.isSearching && !current.hasSearched,
            ) { it.copy(suggestions = intent.items.distinct()) }

        is SearchIntent.PlatformChanged -> current.copy(platform = intent.platform)

        is SearchIntent.ApplyPlatform -> {
            // 没关键词就不会自动重搜，旧平台结果留着只会误导，清掉；有关键词则旧结果
            // 先置灰留着不清屏，ViewModel 紧接着用新平台重搜（Submit 换词开新代次）
            val blank = current.keyword.isBlank()
            current.copy(
                showPlatformDialog = false,
                searchedKeyword = current.searchedKeyword.takeUnless { blank }.orEmpty(),
                isStale = !blank &&
                    (current.songs.isNotEmpty() || current.catalogEntries.isNotEmpty()),
                requestId = current.requestId + 1,
                isSearching = false,
                isLoadingMore = false,
                songs = current.songs.takeUnless { blank }.orEmpty(),
                catalogEntries = current.catalogEntries.takeUnless { blank }.orEmpty(),
                hasSearched = false,
                page = current.page.takeUnless { blank } ?: 0,
                canLoadMore = current.canLoadMore && !blank,
                loadMoreFailed = current.loadMoreFailed && !blank,
                error = null,
                suggestions = emptyList(),
            )
        }

        is SearchIntent.SongClicked -> {
            val sameSong = current.nowPlaying?.identityKey() == intent.song.identityKey()
            // 点当前曲是 toggle（播放器侧已改）：别乐观置 isPlaying=true，
            // 否则暂停时高亮先闪一下再被播放状态纠正回来
            current.copy(
                nowPlaying = intent.song,
                isPlaying = current.isPlaying || !sameSong,
                playWhenReady = current.playWhenReady || !sameSong,
            )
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

    /** 状态机门控：条件不成立原样返回，成立才走 [block] 的状态迁移 */
    private inline fun SearchUiState.gated(
        valid: Boolean,
        block: (SearchUiState) -> SearchUiState,
    ): SearchUiState = takeIf { valid }?.let(block) ?: this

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

    /** 分页合并唯一口径：首屏替换、后续追加，按 [key] 去重；
     * 返回合并列表与净新增数（整页重复时为 0，调用方据此停自动加载）。 */
    private fun <T> mergePage(
        page: Int,
        current: List<T>,
        incoming: List<T>,
        key: (T) -> Any,
    ): Pair<List<T>, Int> {
        val base = current.takeIf { page > 1 }.orEmpty()
        val merged = (base + incoming).distinctBy(key)
        return merged to merged.size - base.size
    }

    /** 同一首歌的身份是「平台 + id」，只按 id 会把跨平台同 id 的歌误去重 */
    private fun Song.identityKey(): String = "${source.name}:$id"
}
