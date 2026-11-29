package com.yieyu.feature.search

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.yieyu.core.domain.model.Song
import kotlinx.coroutines.flow.collect

@Composable
fun SearchRoute(
    onOpenDiscover: () -> Unit = {},
    viewModel: SearchViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LaunchedEffect(viewModel) {
        viewModel.effect.collect { effect ->
            when (effect) {
                is SearchEffect.ShowMessage ->
                    Toast.makeText(context, effect.text, Toast.LENGTH_SHORT).show()
            }
        }
    }

    SearchScreen(state = state, onIntent = viewModel::dispatch, onOpenDiscover = onOpenDiscover)
}

@Composable
fun SearchScreen(
    state: SearchUiState,
    onIntent: (SearchIntent) -> Unit,
    modifier: Modifier = Modifier,
    onOpenDiscover: () -> Unit = {},
) {
    // 下拉卡片的位置：用「平台行的 LayoutCoordinates」在「本屏 Box 的坐标系」里算，
    // 而不是钉死 dp（字体/间距变了也不会错位）。Compose 1.7 没有 positionInParent()，用 localPositionOf。
    val context = LocalContext.current
    var boxCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var rowCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val density = LocalDensity.current
    val menuTopOffset = with(density) {
        val box = boxCoordinates
        val row = rowCoordinates
        if (box != null && row != null) {
            (box.localPositionOf(row, Offset.Zero).y + row.size.height).toDp()
        } else {
            56.dp
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onGloballyPositioned { boxCoordinates = it },
    ) {
        Column(Modifier.fillMaxSize()) {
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
                    color = Color.White.copy(alpha = 0.7f),
                ) {
                    Text(
                        text = "推荐歌单 · 排行榜 ›",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }

            PlatformRow(
                current = state.platform,
                expanded = state.showPlatformDialog,
                onToggle = {
                    onIntent(
                        if (state.showPlatformDialog) {
                            SearchIntent.DismissPlatformDialog
                        } else {
                            SearchIntent.OpenPlatformDialog
                        },
                    )
                },
                onCoordinates = { rowCoordinates = it },
            )

            Text(
                text = "搜索",
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(start = 20.dp, top = 4.dp),
            )

            TextField(
                value = state.keyword,
                onValueChange = { onIntent(SearchIntent.KeywordChanged(it)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                singleLine = true,
                placeholder = { Text("搜索歌曲、歌手、专辑", style = MaterialTheme.typography.bodyLarge) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.White.copy(alpha = 0.55f),
                    unfocusedContainerColor = Color.White.copy(alpha = 0.4f),
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
                shape = RoundedCornerShape(14.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onIntent(SearchIntent.Submit) }),
            )

            if (state.suggestions.isNotEmpty()) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.suggestions) { suggestion ->
                        AssistChip(
                            onClick = { onIntent(SearchIntent.HistoryClicked(suggestion)) },
                            label = { Text(suggestion, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
                Spacer(Modifier.size(8.dp))
            }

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
                    TextButton(onClick = { onIntent(SearchIntent.Retry) }) { Text("重试") }
                }
            }

            if (state.showHistory) {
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
                    TextButton(onClick = { onIntent(SearchIntent.ClearHistory) }) { Text("清空") }
                }
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.history) { keyword ->
                        AssistChip(
                            onClick = { onIntent(SearchIntent.HistoryClicked(keyword)) },
                            label = { Text(keyword, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    state.songs.isNotEmpty() -> LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        itemsIndexed(state.songs, key = { _, song -> song.id }) { index, song ->
                            SongCard(
                                song = song,
                                isActive = state.nowPlaying?.id == song.id && state.isPlaying,
                                onClick = { onIntent(SearchIntent.SongClicked(song, index)) },
                            )
                        }
                        item {
                            Footer(state = state, onLoadMore = { onIntent(SearchIntent.LoadMore) })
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

        // 平台下拉：白底圆角卡片，贴着平台行往下展开（点空白处收起）
        if (state.showPlatformDialog) {
            PlatformScrim(onDismiss = { onIntent(SearchIntent.DismissPlatformDialog) })
            PlatformMenu(
                current = state.platform,
                onSelect = { platform ->
                    onIntent(SearchIntent.PlatformChanged(platform))
                    onIntent(SearchIntent.ApplyPlatform)
                },
                onUnsupported = { platform ->
                    Toast.makeText(
                        context,
                        "${platform.label} 搜索未接入：目前只有网易云有公开搜索接口（解析仍支持其它平台）",
                        Toast.LENGTH_LONG,
                    ).show()
                },
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = 20.dp)
                    .offset(y = menuTopOffset),
            )
        }
    }
}

@Composable
private fun SongCard(song: Song, isActive: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = Color.White.copy(alpha = if (isActive) 0.92f else 0.66f),
        tonalElevation = 0.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AsyncImage(
                model = song.coverUrl,
                contentDescription = null,
                modifier = Modifier.size(48.dp).clip(RoundedCornerShape(10.dp)),
                contentScale = ContentScale.Crop,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = song.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isActive) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = song.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = formatDuration(song.durationMs),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Footer(state: SearchUiState, onLoadMore: () -> Unit) {
    when {
        state.isLoadingMore -> Box(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            contentAlignment = Alignment.Center,
        ) { CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) }

        state.canLoadMore -> {
            LaunchedEffect(state.songs.size) { onLoadMore() }
            Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                Text("加载更多…", style = MaterialTheme.typography.labelSmall)
            }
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

private fun formatDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}
