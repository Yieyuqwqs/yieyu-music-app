package com.yieyu.feature.search

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.CatalogEntry
import com.yieyu.core.domain.model.OnlinePlaylist
import com.yieyu.core.domain.model.SearchKind
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.tr
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.SongActionsSheet
import com.yieyu.core.ui.rememberRetainedLazyListState
import com.yieyu.core.ui.formatDuration
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import com.yieyu.core.ui.highlightCombinedClickable

@Composable
fun SearchRoute(
    /** 首页问候区插槽（app 层注入，feature 层不感知设置/统计） */
    header: @Composable () -> Unit = {},
    onOpenDiscover: () -> Unit = {},
    onOpenArtist: (Song) -> Unit = {},
    onOpenAlbum: (Song) -> Unit = {},
    onOpenPlaylist: (OnlinePlaylist) -> Unit = {},
    viewModel: SearchViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val downloadQuality by viewModel.downloadQuality.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LaunchedEffect(viewModel) {
        viewModel.effect.collect { effect ->
            when (effect) {
                is SearchEffect.ShowMessage ->
                    Toast.makeText(context, effect.text, Toast.LENGTH_SHORT).show()
            }
        }
    }

    SearchScreen(
        state = state,
        onIntent = viewModel::dispatch,
        header = header,
        onOpenDiscover = onOpenDiscover,
        onOpenArtist = onOpenArtist,
        onOpenAlbum = onOpenAlbum,
        onOpenPlaylist = onOpenPlaylist,
        downloadQuality = downloadQuality,
        onLoadParts = viewModel::loadParts,
        onLoadCrossSource = viewModel::loadCrossSource,
    )
}

/** 搜索页顶部区规格：清单顺序即上下顺序，visible 独立求值、过滤后统一渲染 */
private data class SearchSectionSpec(
    val id: String,
    val visible: Boolean,
    val content: @Composable () -> Unit,
)

/** 搜索结果滚动保留键：平台 + 类型 + 已搜查询词三者定一份结果的身份。
 * 换平台/换类型/换词都是另一份列表，各记各的滚动位置，不串到新结果中段；
 * 回到同一份结果（进详情返回、切 Tab 返回）仍恢复原位置。用已搜词不用输入框
 * 词：改词未提交时旧结果还挂着，键不能先变把旧列表位置丢了。 */
internal fun searchResultsScrollKey(
    platform: MusicPlatform,
    kind: SearchKind,
    searchedKeyword: String,
): String = "search:results:${platform.name}:${kind.name}:${searchedKeyword.trim()}"

@Composable
fun SearchScreen(
    state: SearchUiState,
    onIntent: (SearchIntent) -> Unit,
    modifier: Modifier = Modifier,
    header: @Composable () -> Unit = {},
    onOpenDiscover: () -> Unit = {},
    onOpenArtist: (Song) -> Unit = {},
    onOpenAlbum: (Song) -> Unit = {},
    onOpenPlaylist: (OnlinePlaylist) -> Unit = {},
    downloadQuality: AudioQuality? = null,
    /** 菜单「选择分P」拉列表（哔哩多P）；null 不给入口 */
    onLoadParts: (suspend (Song) -> List<com.yieyu.core.domain.model.SongPart>)? = null,
    /** 菜单「换源」拉跨平台同曲候选；null 不给入口 */
    onLoadCrossSource: (suspend (Song) -> List<com.yieyu.core.domain.util.CrossSourceCandidate>)? = null,
) {
    // 下拉卡片的位置：用「平台行的 LayoutCoordinates」在「本屏 Box 的坐标系」里算，
    // 而不是钉死 dp（字体/间距变了也不会错位）。Compose 1.7 没有 positionInParent()，用 localPositionOf。
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val haptics = LocalHapticFeedback.current
    // 收键盘统一走 clearFocus：键盘下去、光标也停，不会留着焦点又弹回来
    val dismissKeyboard: () -> Unit = { focusManager.clearFocus() }

    // 坐标用普通 holder 不用 snapshot state：onGloballyPositioned 在键
    // 盘动画/imePadding 变化时逐帧回调，写 state 会逐帧重组整屏。
    val coordinates = remember {
        object {
            var box: LayoutCoordinates? = null
            var row: LayoutCoordinates? = null
        }
    }
    val density = LocalDensity.current
    fun menuTopOffset(): androidx.compose.ui.unit.Dp = with(density) {
        coordinates.box?.takeIf { it.isAttached }?.let { box ->
            coordinates.row?.takeIf { it.isAttached }?.let { row ->
                (box.localPositionOf(row, Offset.Zero).y + row.size.height).toDp()
            }
        } ?: 56.dp
    }

    // 长按 / ⋯ 打开的歌曲操作菜单
    var sheetSong by remember { mutableStateOf<Song?>(null) }
    val openActions: (Song) -> Unit = { song ->
        // 打开前刷新收藏态，别处改过收藏这里不能拿旧的
        onIntent(SearchIntent.RefreshFavorites)
        sheetSong = song
    }

    // 滚动位置按语义键保留：键带平台/类型/已搜词（见 searchResultsScrollKey）；
    // 结果未加载（当前类型为空）时 itemCount 传 null 不钳制，保留位置等结果回来
    // 再判，免得空列表那一帧把位置钳到顶部丢掉（见 retainedClampTarget）
    val listState = rememberRetainedLazyListState(
        searchResultsScrollKey(state.platform, state.kind, state.searchedKeyword),
        itemCount = (when (state.kind) {
            SearchKind.SONG -> state.songs.size
            else -> state.catalogEntries.size
        } + 1).takeUnless { state.currentKindEmpty },
    )
    val currentState by rememberUpdatedState(state)
    val currentOnIntent by rememberUpdatedState(onIntent)

    // 拖动结果列表收键盘
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling -> scrolling.takeIf { it }?.let { dismissKeyboard() } }
    }

    // 距底 5 项触发加载更多：只看滚动位置，不靠页脚进组合
    // （页脚一进组合就触发会在短列表/回弹时连翻打接口）
    LaunchedEffect(listState) {
        snapshotFlow {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            val s = currentState
            LoadMoreSignal(
                nearEnd = info.totalItemsCount > 0 &&
                    lastVisible >= info.totalItemsCount - 1 - LOAD_MORE_THRESHOLD,
                canLoadMore = s.canLoadMore,
                busy = s.isSearching || s.isLoadingMore,
                stale = s.isStale,
                failed = s.loadMoreFailed,
                page = s.page,
                songCount = when (s.kind) {
                    SearchKind.SONG -> s.songs.size
                    else -> s.catalogEntries.size
                },
            )
        }
            .distinctUntilChanged()
            .collect { signal ->
                signal.takeIf {
                    it.nearEnd && it.canLoadMore && !it.busy && !it.stale && !it.failed
                }?.let { currentOnIntent(SearchIntent.LoadMore) }
            }
    }

    // 新搜索提交时把旧列表滚回顶部（结果回来直接从头看）；
    // 只在 isSearching 的那一刻触发，从别的页面返回不丢滚动位置
    LaunchedEffect(state.searchedKeyword, state.platform) {
        state.takeIf { it.isSearching && !it.currentKindEmpty }
            ?.let { listState.scrollToItem(0) }
    }

    // 平台菜单展开时按返回只收菜单，不退出 App
    BackHandler(enabled = state.showPlatformDialog) {
        onIntent(SearchIntent.DismissPlatformDialog)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onGloballyPositioned { coordinates.box = it },
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .imePadding(),
        ) {
            // 问候头+发现行：打字/出结果后收起让位给结果区（见 showHomeHeader），
            // 不收的话固定头+底栏+键盘把结果挤到看不见歌名
            AnimatedVisibility(
                visible = state.showHomeHeader,
                enter = fadeIn(tween(220)) + expandVertically(tween(240)),
                exit = fadeOut(tween(180)) + shrinkVertically(tween(240)),
            ) {
                Column {
                    header()
                    // 发现入口：不改底部 Tab，多一条"逛"的路就够
                    Row(
                modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "发现",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    onClick = onOpenDiscover,
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                ) {
                    Text(
                        text = "网易云推荐歌单 · 排行榜 ›",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
                    }
                }
            }

            PlatformRow(
                current = state.platform,
                expanded = state.showPlatformDialog,
                onToggle = {
                    state.showPlatformDialog.takeIf { it }?.let {
                        onIntent(SearchIntent.DismissPlatformDialog)
                    } ?: run {
                        dismissKeyboard()
                        onIntent(SearchIntent.OpenPlatformDialog)
                    }
                },
                onCoordinates = { coordinates.row = it },
            )

            AnimatedVisibility(
                visible = state.showHomeHeader,
                enter = fadeIn(tween(220)) + expandVertically(tween(240)),
                exit = fadeOut(tween(180)) + shrinkVertically(tween(240)),
            ) {
                Text(
                    text = "搜索",
                    style = MaterialTheme.typography.displaySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.padding(start = 20.dp, top = 4.dp),
                )
            }

            TextField(
                value = state.keyword,
                onValueChange = { onIntent(SearchIntent.KeywordChanged(it)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                singleLine = true,
                placeholder = { Text(tr("搜索歌曲、歌手、专辑", "Search songs, artists, albums"), style = MaterialTheme.typography.bodyLarge) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = state.keyword.takeIf { it.isNotEmpty() }?.let {
                    {
                        IconButton(
                            // 清除只清关键词/结果，不收键盘：接着就能打新词，不闪烁
                            onClick = { onIntent(SearchIntent.KeywordChanged("")) },
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "清除关键词")
                        }
                    }
                },
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.80f),
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.68f),
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
                shape = RoundedCornerShape(14.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        dismissKeyboard()
                        onIntent(SearchIntent.Submit)
                    },
                ),
            )

            // 顶部区表：顺序即上下顺序，各区 visible 独立求值
            listOf(
                // 新搜索在途且旧结果还在：顶部细进度条，列表置灰保留，不清屏转圈
                SearchSectionSpec(
                    "search.progress",
                    state.isSearching && !state.currentKindEmpty,
                ) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp),
                    )
                    Spacer(Modifier.size(8.dp))
                },

                SearchSectionSpec("search.suggestions", state.suggestions.isNotEmpty()) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(state.suggestions, key = { it }) { suggestion ->
                            CapsuleChip(
                                selected = false,
                                onClick = {
                                    dismissKeyboard()
                                    onIntent(SearchIntent.HistoryClicked(suggestion))
                                },
                                label = { Text(suggestion, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    }
                    Spacer(Modifier.size(8.dp))
                },

                // 搜索类型（最小骨架，视觉待预览确认）：只展示当前平台声明
                // 支持的类型；单类型平台不占一行
                SearchSectionSpec("search.kinds", state.supportedKinds.size > 1) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(
                            SearchKind.entries.filter { it in state.supportedKinds },
                            key = { it.name },
                        ) { kind ->
                            CapsuleChip(
                                selected = kind == state.kind,
                                onClick = { onIntent(SearchIntent.KindChanged(kind)) },
                                label = { Text(kind.label, maxLines = 1) },
                            )
                        }
                    }
                    Spacer(Modifier.size(8.dp))
                },

                SearchSectionSpec("search.error", state.error != null) {
                    state.error?.let { message ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            // 加载更多失败走页脚的手动重试，这里再给一个会变成整页重搜
                            listOf<@Composable () -> Unit>(
                                {},
                                {
                                    TextButton(onClick = { onIntent(SearchIntent.Retry) }) {
                                        Text(tr("重试", "Retry"))
                                    }
                                },
                            )[(!state.loadMoreFailed).compareTo(false)]()
                        }
                    }
                },

                SearchSectionSpec("search.history", state.showHistory) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "最近搜索",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { onIntent(SearchIntent.ClearHistory) }) { Text(tr("清空", "Clear")) }
                    }
                    LazyRow(
                        state = rememberRetainedLazyListState(
                            "search:history",
                            itemCount = state.history.size,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(state.history, key = { it }) { keyword ->
                            CapsuleChip(
                                selected = false,
                                onClick = {
                                    dismissKeyboard()
                                    onIntent(SearchIntent.HistoryClicked(keyword))
                                },
                                label = { Text(keyword, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    }
                },

                SearchSectionSpec("search.hot", state.showHotKeywords) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "热搜 · 网易云",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    LazyRow(
                        state = rememberRetainedLazyListState(
                            "search:hot",
                            itemCount = state.hotKeywords.size,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(state.hotKeywords, key = { it }) { keyword ->
                            CapsuleChip(
                                selected = false,
                                onClick = {
                                    dismissKeyboard()
                                    onIntent(SearchIntent.HistoryClicked(keyword))
                                },
                                label = {
                                    Text(
                                        keyword,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                    Text(
                        text = "热词来自网易云公开热搜，点按用当前平台搜索",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 20.dp, top = 4.dp),
                    )
                },
            ).filter { it.visible }.forEach { section ->
                key(section.id) { section.content() }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    // 按 kind 分发：目录类结果不被旧 songs 挡住，
                    // 歌曲类也不被旧目录挡住
                    state.kind == SearchKind.SONG &&
                        state.songs.isNotEmpty() -> {
                        // 改词/新搜索时旧结果置灰，动画过渡不跳变；alpha 在 graphicsLayer 里读，
                        // 动画帧只重绘不重组整列（旧实现 Modifier.alpha 在组合阶段读，逐帧重组 LazyColumn）
                        val listAlpha = animateFloatAsState(
                            targetValue = listOf(1f, 0.45f)[state.isStale.compareTo(false)],
                            label = "staleResultsAlpha",
                        )
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer { alpha = listAlpha.value },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            itemsIndexed(
                                state.songs,
                                key = { _, song -> "${song.source.name}:${song.id}" },
                                contentType = { _, _ -> "song" },
                            ) { index, song ->
                                val isCurrent = state.nowPlaying?.id == song.id &&
                                    state.nowPlaying?.source == song.source
                                SongCard(
                                    song = song,
                                    // 缓冲时 isPlaying=false 但意图在播：高亮不闪退
                                    isActive = isCurrent &&
                                        (state.isPlaying || state.playWhenReady),
                                    isBuffering = isCurrent && state.isBuffering &&
                                        (state.isPlaying || state.playWhenReady),
                                    onClick = {
                                        dismissKeyboard()
                                        haptics.performHapticFeedback(
                                            HapticFeedbackType.TextHandleMove,
                                        )
                                        onIntent(SearchIntent.SongClicked(song, index))
                                    },
                                    onOpenActions = { openActions(song) },
                                    onOpenArtist = onOpenArtist,
                                    onOpenAlbum = onOpenAlbum,
                                )
                            }
                            item(contentType = "footer") {
                                Footer(
                                    state = state,
                                    onLoadMore = { onIntent(SearchIntent.LoadMore) },
                                    onRetryLoadMore = {
                                        onIntent(SearchIntent.LoadMoreRetry)
                                    },
                                )
                            }
                        }
                    }

                    state.kind != SearchKind.SONG &&
                        state.catalogEntries.isNotEmpty() -> {
                        val catalogAlpha = animateFloatAsState(
                            targetValue = listOf(1f, 0.45f)[state.isStale.compareTo(false)],
                            label = "staleCatalogAlpha",
                        )
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer { alpha = catalogAlpha.value },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(
                                state.catalogEntries,
                                key = { "${state.kind.name}:${it.id}" },
                                contentType = { "catalog" },
                            ) { entry ->
                                CatalogEntryCard(
                                    entry = entry,
                                    onClick = {
                                        dismissKeyboard()
                                        when (entry) {
                                            is CatalogEntry.Album -> onOpenAlbum(
                                                Song(
                                                    id = "",
                                                    title = "",
                                                    artist = entry.summary.artist.orEmpty(),
                                                    album = entry.summary.name,
                                                    albumId = entry.summary.id,
                                                    artistId = entry.summary.artistId,
                                                    coverUrl = entry.summary.coverUrl,
                                                    source = entry.summary.source,
                                                ),
                                            )
                                            is CatalogEntry.Artist -> onOpenArtist(
                                                Song(
                                                    id = "",
                                                    title = "",
                                                    artist = entry.summary.name,
                                                    artistId = entry.summary.id,
                                                    coverUrl = entry.summary.avatarUrl,
                                                    source = entry.summary.source,
                                                ),
                                            )
                                            is CatalogEntry.Playlist ->
                                                onOpenPlaylist(entry.summary)
                                        }
                                    },
                                )
                            }
                            item(contentType = "footer") {
                                Footer(
                                    state = state,
                                    onLoadMore = { onIntent(SearchIntent.LoadMore) },
                                    onRetryLoadMore = {
                                        onIntent(SearchIntent.LoadMoreRetry)
                                    },
                                )
                            }
                        }
                    }

                    state.isSearching -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                        CircularProgressIndicator()
                    }

                    state.showEmpty -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                        Text("没有找到结果", style = MaterialTheme.typography.bodyMedium)
                    }

                    !state.hasSearched && state.history.isEmpty() -> Box(
                        Modifier.fillMaxSize(),
                        Alignment.Center,
                    ) {
                        Text(
                            text = "输入关键词，从${state.platform.label}找歌",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    else -> Unit
                }
            }
        }

        // 平台下拉：全屏 Dialog 承载，scrim 盖住底栏在内的整个窗口，
        // 菜单展开时底栏点不到；返回键先收菜单（Dialog 自带 + 上面 BackHandler 兜底）
        if (state.showPlatformDialog) {
            Dialog(
                onDismissRequest = { onIntent(SearchIntent.DismissPlatformDialog) },
                properties = DialogProperties(usePlatformDefaultWidth = false),
            ) {
                Box(Modifier.fillMaxSize()) {
                    PlatformScrim(
                        onDismiss = { onIntent(SearchIntent.DismissPlatformDialog) },
                    )
                    PlatformMenu(
                        current = state.platform,
                        onSelect = { platform ->
                            onIntent(SearchIntent.PlatformChanged(platform))
                            onIntent(SearchIntent.ApplyPlatform)
                        },
                        onUnsupported = { platform ->
                            Toast.makeText(
                                context,
                                "${platform.label}未接入：没有可用的匿名公开搜索接口（实测确认）",
                                Toast.LENGTH_LONG,
                            ).show()
                        },
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(start = 20.dp)
                            .offset(y = menuTopOffset()),
                    )
                }
            }
        }

        // 歌曲操作菜单（共享组件，core/ui）：下一首/入队/收藏/下载/歌手/专辑
        sheetSong?.let { song ->
            SongActionsSheet(
                song = song,
                isFavorite = "${song.source.name}:${song.id}" in state.favoriteKeys,
                onDismiss = { sheetSong = null },
                onPlayNext = {
                    sheetSong = null
                    onIntent(SearchIntent.PlayNext(song))
                },
                onEnqueue = {
                    sheetSong = null
                    onIntent(SearchIntent.Enqueue(song))
                },
                onToggleFavorite = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    sheetSong = null
                    onIntent(SearchIntent.ToggleFavorite(song))
                },
                onDownload = { quality ->
                    sheetSong = null
                    onIntent(SearchIntent.DownloadSong(song, quality))
                },
                downloadQuality = downloadQuality,
                onOpenArtist = song.takeUnless {
                    it.artistId.isNullOrBlank() && it.artist.isBlank()
                }?.let {
                    {
                        sheetSong = null
                        onOpenArtist(song)
                    }
                },
                onOpenAlbum = song.takeUnless {
                    it.albumId.isNullOrBlank() && it.album.isNullOrBlank()
                }?.let {
                    {
                        sheetSong = null
                        onOpenAlbum(song)
                    }
                },
                // 分P入口只给哔哩歌（多P视频），其余平台不给假入口
                onLoadParts = song.source.takeIf {
                    it == com.yieyu.core.domain.repository.MusicPlatform.BILIBILI
                }?.let { onLoadParts?.let { load -> { load(song) } } },
                onPlayPart = song.source.takeIf {
                    it == com.yieyu.core.domain.repository.MusicPlatform.BILIBILI
                }?.let {
                    { part, parts ->
                        sheetSong = null
                        onIntent(SearchIntent.PlayPart(part, parts))
                    }
                },
                onLoadCrossSource = onLoadCrossSource?.let { load -> { load(song) } },
                onPlayCrossSource = onLoadCrossSource?.let {
                    { candidate ->
                        sheetSong = null
                        onIntent(SearchIntent.PlayCrossSource(song, candidate))
                    }
                },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SongCard(
    song: Song,
    isActive: Boolean,
    isBuffering: Boolean,
    onClick: () -> Unit,
    onOpenActions: () -> Unit,
    onOpenArtist: (Song) -> Unit = {},
    onOpenAlbum: (Song) -> Unit = {},
) {
    val haptics = LocalHapticFeedback.current
    val shape = RoundedCornerShape(16.dp)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surface.copy(
            alpha = listOf(0.82f, 0.92f)[isActive.compareTo(false)],
        ),
        tonalElevation = 0.dp,
        modifier = Modifier
            .fillMaxWidth()
            .highlightCombinedClickable(
                shape = shape,
                onClick = onClick,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onOpenActions()
                },
            ),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 统一封面组件：占位 + 淡入，不再是透明空洞
            CoverImage(
                model = song.coverUrl,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                shape = RoundedCornerShape(10.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = song.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = listOf(FontWeight.Normal, FontWeight.SemiBold)
                        [isActive.compareTo(false)],
                    color = listOf(
                        MaterialTheme.colorScheme.onSurface,
                        MaterialTheme.colorScheme.primary,
                    )[isActive.compareTo(false)],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    // 长标题跑马灯只给正在播的那行（与歌单/下载/曲库三处 SongLine 口径一致）：全列表长标题一起滚，
                    // 每行一份 marquee 动画+文本重排，滚动时叠加掉帧
                    modifier = listOf(Modifier, Modifier.basicMarquee())
                        [isActive.compareTo(false)],
                )
                song.tags.takeIf { it.isNotEmpty() }?.let { tags ->
                    Text(
                        text = tags.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                    )
                }
                com.yieyu.core.ui.ArtistAlbumText(
                    song = song,
                    onOpenArtist = onOpenArtist,
                    onOpenAlbum = onOpenAlbum,
                )
            }
            // 右侧内容表：0 时长 / 1 缓冲转圈
            listOf<@Composable () -> Unit>(
                {
                    Text(
                        text = formatDuration(song.durationMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(8.dp))
                },
            )[isBuffering.compareTo(false)]()
            IconButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onOpenActions()
                },
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    Icons.Default.MoreVert,
                    contentDescription = "更多操作：${song.title}",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** 目录搜索结果行（最小骨架）：封面 + 名称 + 平台给的计数信息 */
@Composable
private fun CatalogEntryCard(entry: CatalogEntry, onClick: () -> Unit) {
    val (title, subtitle, cover) = when (entry) {
        is CatalogEntry.Album -> Triple(
            entry.summary.name,
            listOfNotNull(
                entry.summary.artist,
                entry.summary.publishYear,
                entry.summary.songCount.takeIf { it > 0 }?.let { "$it 首" },
            ).joinToString(" · "),
            entry.summary.coverUrl,
        )
        is CatalogEntry.Artist -> Triple(
            entry.summary.name,
            listOfNotNull(
                entry.summary.aliases.firstOrNull(),
                entry.summary.songCount.takeIf { it > 0 }?.let { "$it 首歌" },
                entry.summary.albumCount.takeIf { it > 0 }?.let { "$it 张专辑" },
            ).joinToString(" · "),
            entry.summary.avatarUrl,
        )
        is CatalogEntry.Playlist -> Triple(
            entry.summary.name,
            listOfNotNull(
                entry.summary.creator,
                entry.summary.trackCount.takeIf { it > 0 }?.let { "$it 首" },
            ).joinToString(" · "),
            entry.summary.coverUrl,
        )
    }
    val shape = RoundedCornerShape(16.dp)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
        tonalElevation = 0.dp,
        modifier = Modifier
            .fillMaxWidth()
            .highlightCombinedClickable(shape = shape, onClick = onClick, onLongClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoverImage(
                model = cover,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                shape = RoundedCornerShape(10.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                subtitle.takeIf { it.isNotBlank() }?.let { text ->
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun Footer(state: SearchUiState, onLoadMore: () -> Unit, onRetryLoadMore: () -> Unit) {
    when {
        state.isLoadingMore -> Box(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            contentAlignment = Alignment.Center,
        ) { CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) }

        // 加载更多失败后绝不自动重试（以前失败态切回 canLoadMore 会让
        // LaunchedEffect 重新进入、持久失败时无限打接口），只给手动重试
        state.loadMoreFailed && !state.isStale -> Box(
            Modifier.fillMaxWidth().padding(12.dp),
            contentAlignment = Alignment.Center,
        ) {
            TextButton(onClick = onRetryLoadMore) { Text("加载失败，点此重试") }
        }

        state.isStale -> Box(
            Modifier.fillMaxWidth().padding(12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = listOf(
                    "结果已过期，提交新关键词后更新", "正在搜索…",
                )[state.isSearching.compareTo(false)],
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // 自动加载靠距底触发；页脚按钮是兜底（无障碍/触发没赶上时手动点）
        state.canLoadMore -> Box(
            Modifier.fillMaxWidth().padding(12.dp),
            contentAlignment = Alignment.Center,
        ) {
            TextButton(onClick = onLoadMore) { Text("加载更多") }
        }

        else -> Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
            Text(
                text = "没有更多了",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 距底加载的触发信号：任一字段变化都重新评估，distinct 后不会连发 */
private data class LoadMoreSignal(
    val nearEnd: Boolean,
    val canLoadMore: Boolean,
    val busy: Boolean,
    val stale: Boolean,
    val failed: Boolean,
    val page: Int,
    val songCount: Int,
)

/** 距列表底部还剩几项时预加载下一页 */
private const val LOAD_MORE_THRESHOLD = 5
