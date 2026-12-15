package com.yieyu.feature.search

import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.SearchKind
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.domain.repository.SearchHistoryRepository
import com.yieyu.core.domain.repository.SongPartsRepository
import com.yieyu.core.domain.usecase.SearchMusicUseCase
import com.yieyu.core.domain.usecase.GetHotKeywordsUseCase
import com.yieyu.core.domain.usecase.GetSuggestionsUseCase
import com.yieyu.core.mvi.MviViewModel
import com.yieyu.core.mvi.Reducer
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@HiltViewModel
class SearchViewModel @Inject constructor(
    private val searchMusic: SearchMusicUseCase,
    private val historyRepository: SearchHistoryRepository,
    private val sourceSettings: MusicSourceSettings,
    private val getSuggestions: GetSuggestionsUseCase,
    private val getHotKeywords: GetHotKeywordsUseCase,
    private val player: MusicPlayer,
    private val favorites: FavoriteRepository,
    private val downloads: DownloadRepository,
    private val songParts: SongPartsRepository,
) : MviViewModel<SearchUiState, SearchIntent, SearchEffect>(SearchUiState()) {

    override val reducer: Reducer<SearchUiState, SearchIntent> = SearchReducer

    /** 上次选择的下载音质（与设置页默认音质同一份），菜单音质板块高亮它 */
    val downloadQuality: kotlinx.coroutines.flow.StateFlow<AudioQuality> =
        downloads.downloadQuality

    private var searchJob: Job? = null
    private var suggestionJob: Job? = null

    /** 搜索结果投机预解析的防抖任务：新一轮结果到就取消上一轮 */
    private var prefetchJob: Job? = null

    init {
        viewModelScope.launch {
            try {
                player.state.collect { playback ->
                    reduce {
                        it.copy(
                            nowPlaying = playback.currentSong,
                            isPlaying = playback.isPlaying,
                            playWhenReady = playback.playWhenReady,
                            isBuffering = playback.isBuffering,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sendEffect(SearchEffect.ShowMessage("播放状态同步失败：${e.message ?: "未知错误"}"))
            }
        }
        dispatch(SearchIntent.LoadHistory)
        dispatch(SearchIntent.LoadHotKeywords)
        dispatch(SearchIntent.LoadPlatform)
        dispatch(SearchIntent.RefreshFavorites)
    }

    /** 搜索类 Intent 在 dispatch 当下同步启动/取消任务，参数取 reduce 后的状态快照。 */
    override fun onDispatch(
        intent: SearchIntent,
        before: SearchUiState,
        after: SearchUiState,
    ) {
        when (intent) {
            is SearchIntent.KeywordChanged -> {
                // 改词使在途搜索失效：取消任务，Reducer 已用代次兜底
                (after.requestId != before.requestId).takeIf { it }?.let {
                    searchJob?.cancel()
                }
                // 旧结果的预解析也作废：用户已经在改词了，别为旧列表打解析
                prefetchJob?.cancel()
                loadSuggestions(intent.value)
            }

            is SearchIntent.Submit, is SearchIntent.Retry, is SearchIntent.HistoryClicked,
            is SearchIntent.KindChanged -> {
                (after.requestId != before.requestId && after.isSearching)
                    .takeIf { it }?.let {
                        startSearch(
                            page = 1,
                            keyword = after.searchedKeyword,
                            platform = after.platform,
                            requestId = after.requestId,
                        )
                    }
            }

            is SearchIntent.LoadMore, is SearchIntent.LoadMoreRetry -> {
                (!before.isLoadingMore && after.isLoadingMore).takeIf { it }?.let {
                    startSearch(
                        page = after.page + 1,
                        keyword = after.searchedKeyword,
                        platform = after.platform,
                        requestId = after.requestId,
                    )
                }
            }

            is SearchIntent.ApplyPlatform -> searchJob?.cancel()

            else -> Unit
        }
    }

    override suspend fun process(intent: SearchIntent) {
        try {
            when (intent) {
                SearchIntent.LoadPlatform -> {
                    val platform = sourceSettings.platform()
                    dispatch(
                        SearchIntent.PlatformLoaded(platform, searchMusic.kinds(platform)),
                    )
                }

                is SearchIntent.ApplyPlatform -> {
                    sourceSettings.update(currentState().platform)
                    val platform = sourceSettings.platform()
                    dispatch(
                        SearchIntent.PlatformLoaded(platform, searchMusic.kinds(platform)),
                    )
                    sendEffect(SearchEffect.ShowMessage("已切换到${currentState().platform.label}"))
                    // 换源后立刻用新平台重搜：否则用户切了平台还看着上一份（或空白）结果
                    currentState().keyword.isNotBlank().takeIf { it }?.let {
                        dispatch(SearchIntent.Submit)
                    }
                }

                is SearchIntent.LoadHistory ->
                    dispatch(SearchIntent.HistoryLoaded(historyRepository.history()))

                is SearchIntent.LoadHotKeywords ->
                    dispatch(SearchIntent.HotKeywordsLoaded(getHotKeywords()))

                is SearchIntent.ClearHistory -> {
                    historyRepository.clear()
                    dispatch(SearchIntent.HistoryLoaded(emptyList()))
                }

                is SearchIntent.SongClicked -> startPlayback(intent)

                is SearchIntent.PlayNext -> {
                    player.playNext(intent.song)
                    sendEffect(SearchEffect.ShowMessage("下一首播放：${intent.song.title}"))
                }

                is SearchIntent.Enqueue -> {
                    player.enqueue(intent.song)
                    sendEffect(SearchEffect.ShowMessage("已加入队列：${intent.song.title}"))
                }

                is SearchIntent.ToggleFavorite -> toggleFavorite(intent.song)

                is SearchIntent.DownloadSong -> downloadSong(intent.song, intent.quality)

                is SearchIntent.PlayPart -> {
                    player.play(intent.part.song, intent.parts.map { it.song })
                    sendEffect(
                        SearchEffect.ShowMessage(
                            "P${intent.part.page}：${intent.part.title}",
                        ),
                    )
                }

                is SearchIntent.PlayCrossSource -> {
                    val current = player.state.value.currentSong
                    val isCurrent = current != null &&
                        current.source == intent.original.source &&
                        current.id == intent.original.id
                    isCurrent.takeIf { it }?.let {
                        player.replaceCurrent(intent.candidate.song)
                    } ?: player.play(intent.candidate.song)
                    sendEffect(
                        SearchEffect.ShowMessage(
                            "已换源：${intent.candidate.song.source.label} · ${intent.candidate.song.title}",
                        ),
                    )
                }

                is SearchIntent.RefreshFavorites -> dispatch(
                    SearchIntent.FavoritesLoaded(
                        favorites.favorites().map { it.favoriteKey() }.toSet(),
                    ),
                )

                else -> Unit
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            sendEffect(SearchEffect.ShowMessage(e.message ?: "操作失败"))
        }
    }

    // ---- 歌曲操作菜单入口（UI 经 Intent 调用，这里是同一套逻辑的显式 API）----

    /** 菜单「选择分P」展开时拉列表（哔哩多P）；失败抛给菜单如实呈现 */
    suspend fun loadParts(song: Song): List<com.yieyu.core.domain.model.SongPart> =
        songParts.parts(song)

    /** 菜单「换源」展开时找其他平台同曲候选；全平台搜索失败抛给菜单如实呈现 */
    suspend fun loadCrossSource(
        song: Song,
    ): List<com.yieyu.core.domain.util.CrossSourceCandidate> {
        val finder = com.yieyu.core.domain.usecase.CrossSourceFinder { platform, keyword ->
            searchMusic(keyword, page = 1, pageSize = 20, platform = platform).getOrThrow()
        }
        val result = finder.find(song)
        return result.takeUnless {
            it.candidates.isEmpty() && it.failedPlatforms.isNotEmpty() &&
                it.failedPlatforms.size == it.searchedPlatforms.size
        }?.candidates ?: throw IllegalStateException(
            "其他平台搜索都失败了（${result.failedPlatforms.joinToString("、") { it.label }}），检查网络后再试",
        )
    }

    fun playNext(song: Song) = dispatch(SearchIntent.PlayNext(song))

    fun enqueue(song: Song) = dispatch(SearchIntent.Enqueue(song))

    fun toggleFavorite(song: Song) {
        favorites.toggle(song)
        dispatch(
            SearchIntent.FavoritesLoaded(
                favorites.favorites().map { it.favoriteKey() }.toSet(),
            ),
        )
        sendEffect(
            SearchEffect.ShowMessage(
                listOf(
                    "已取消收藏：${song.title}",
                    "已收藏：${song.title}",
                )[favorites.isFavorite(song).compareTo(false)],
            ),
        )
    }

    fun downloadSong(song: Song, quality: AudioQuality) {
        downloads.hasTargetDir.takeIf { it }?.let {
            val added = downloads.enqueueRememberingQuality(listOf(song), quality)
            sendEffect(
                SearchEffect.ShowMessage(
                    listOf(
                        "已在下载队列或已下载：${song.title}",
                        "已加入下载队列（${quality.label}）：${song.title}",
                    )[(added > 0).compareTo(false)],
                ),
            )
        } ?: sendEffect(
            SearchEffect.ShowMessage("还没有选择下载目录，先去下载页选一个"),
        )
    }

    private fun Song.favoriteKey(): String = "${source.name}:$id"

    private fun loadSuggestions(rawKeyword: String) {
        suggestionJob?.cancel()
        val keyword = rawKeyword.trim()
        keyword.takeIf { it.length >= 2 }?.let {
            suggestionJob = viewModelScope.launch {
                delay(SUGGEST_DEBOUNCE_MS)
                val items = try {
                    getSuggestions(keyword, currentState().platform)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
                // 联想接口不响应取消时，旧结果靠关键词比对在 Reducer 里被丢弃
                ensureActive()
                dispatch(SearchIntent.SuggestionsLoaded(items, keyword))
            }
        } ?: dispatch(SearchIntent.SuggestionsLoaded(emptyList(), keyword))
    }

    private fun startSearch(page: Int, keyword: String, platform: MusicPlatform, requestId: Long) {
        keyword.takeIf { it.isNotBlank() }?.let {
            startSearchByKind(page, keyword, platform, requestId)
        }
    }

    private fun startSearchByKind(
        page: Int,
        keyword: String,
        platform: MusicPlatform,
        requestId: Long,
    ) {
        val kind = currentState().kind
        when (kind) {
            SearchKind.SONG -> startSongSearch(page, keyword, platform, requestId)
            else -> startCatalogSearch(page, keyword, platform, requestId, kind)
        }
    }

    private fun startSongSearch(
        page: Int,
        keyword: String,
        platform: MusicPlatform,
        requestId: Long,
    ) {
        // 单一搜索 Job：新请求取消旧的，旧请求即使不响应取消，
        // 结果也会被 Reducer 的代次校验丢弃
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            val result = try {
                searchMusic.page(keyword, page, PAGE_SIZE, platform)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            ensureActive()
            result
                .onSuccess { songPage ->
                    val songs = songPage.songs
                    dispatch(
                        SearchIntent.ResultArrived(
                            songs = songs,
                            page = page,
                            hasMore = songPage.hasMore,
                            requestId = requestId,
                            keyword = keyword,
                            platform = platform,
                        ),
                    )
                    // 秒播预解析：第一页结果被接受后，防抖一小段时间再预解析排在最前的候选（节流/计费口径在播放器内）。防抖是为了
                    // 躲开「结果刚出用户立刻改词重搜」——那批结果根本不会被点，预解析纯属浪费解析通道。
                    (page == 1 && songs.isNotEmpty() &&
                        currentState().requestId == requestId).takeIf { it }?.let {
                        prefetchJob?.cancel()
                        prefetchJob = viewModelScope.launch {
                            delay(PREFETCH_DEBOUNCE_MS)
                            (currentState().requestId == requestId).takeIf { it }
                                ?.let {
                                    runCatching { player.prefetchCandidates(songs) }
                                }
                        }
                    }
                    // 只有结果被接受（代次仍是当前）才写历史/弹提示
                    (page == 1 && currentState().requestId == requestId)
                        .takeIf { it }?.let {
                            songs.takeIf { it.isNotEmpty() }?.let {
                                runCatching { historyRepository.add(keyword) }
                                    .onFailure { error ->
                                        (error as? CancellationException)
                                            ?.let { throw it }
                                    }
                                dispatch(
                                    SearchIntent.HistoryLoaded(
                                        runCatching { historyRepository.history() }
                                            .getOrElse { error ->
                                                (error as? CancellationException)
                                                    ?.let { throw it }
                                                currentState().history
                                            },
                                    ),
                                )
                            } ?: sendEffect(
                                SearchEffect.ShowMessage("没有找到结果"),
                            )
                        }
                }
                .onFailure { error ->
                    (error as? CancellationException)?.let { throw it }
                    dispatch(
                        SearchIntent.Failed(
                            message = error.message ?: "搜索失败",
                            requestId = requestId,
                            page = page,
                        ),
                    )
                    (page == 1 && currentState().requestId == requestId)
                        .takeIf { it }?.let {
                            sendEffect(
                                SearchEffect.ShowMessage(error.message ?: "搜索失败"),
                            )
                        }
                }
        }
    }

    /** 目录搜索（歌手/专辑/歌单）：与歌曲搜索共用同一个 searchJob 与代次，切类型/改词取消在途请求；
     * 失败走同一条 Failed（首屏留旧结果、加载更多停自动重试），不连环重试打接口。 */
    private fun startCatalogSearch(
        page: Int,
        keyword: String,
        platform: MusicPlatform,
        requestId: Long,
        kind: SearchKind,
    ) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            val result = try {
                searchMusic.catalog(keyword, kind, page, PAGE_SIZE, platform)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            ensureActive()
            result
                .onSuccess { catalogPage ->
                    dispatch(
                        SearchIntent.CatalogResultArrived(
                            entries = catalogPage.items,
                            page = page,
                            hasMore = catalogPage.hasNext,
                            requestId = requestId,
                            keyword = keyword,
                            platform = platform,
                            kind = kind,
                        ),
                    )
                    (page == 1 && catalogPage.items.isEmpty() &&
                        currentState().requestId == requestId).takeIf { it }?.let {
                        sendEffect(SearchEffect.ShowMessage("没有找到结果"))
                    }
                }
                .onFailure { error ->
                    (error as? CancellationException)?.let { throw it }
                    dispatch(
                        SearchIntent.Failed(
                            message = error.message ?: "搜索失败",
                            requestId = requestId,
                            page = page,
                        ),
                    )
                    (page == 1 && currentState().requestId == requestId)
                        .takeIf { it }?.let {
                            sendEffect(
                                SearchEffect.ShowMessage(error.message ?: "搜索失败"),
                            )
                        }
                }
        }
    }

    private fun startPlayback(intent: SearchIntent.SongClicked) {
        val songs = currentState().songs
        // 下标指向的必须还是同一首（平台+id），列表变了就按身份找，找不到就单曲播
        val index = intent.index
            .takeIf { it in songs.indices && songs[it].isSameSong(intent.song) }
            ?: songs.indexOfFirst { it.isSameSong(intent.song) }

        index.takeIf { it >= 0 }?.let { player.setQueue(songs, it) }
            ?: player.play(intent.song)
    }

    private fun com.yieyu.core.domain.model.Song.isSameSong(
        other: com.yieyu.core.domain.model.Song,
    ): Boolean = id == other.id && source == other.source

    private companion object {
        const val PAGE_SIZE = 24
        const val SUGGEST_DEBOUNCE_MS = 260L
        const val PREFETCH_DEBOUNCE_MS = 400L
    }
}
