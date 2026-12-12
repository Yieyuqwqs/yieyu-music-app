package com.yieyu.music

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.rememberRetainedLazyListState

/**
 * 发现页：推荐歌单 + 排行榜。**目录是网易云专属**（其它平台没有接目录接口），
 * 标题与入口文案都明示，避免用户以为切了平台目录也跟着切。
 *
 * 入口在搜索页顶部（不改底部 Tab）：底部导航一变，所有页面的返回栈行为都要跟着复验，
 * 而这一页只是"多一条逛的路"，不值得冒那个险。
 */
@Composable
fun DiscoverRoute(
    onBack: () -> Unit,
    onOpenPlaylist: (String) -> Unit,
    viewModel: DiscoverViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    Column(Modifier.fillMaxSize()) {
        SimpleTopBar(title = "发现 · 网易云", onBack = onBack)
        HomeGreetingHeader(fallbackZh = "逛一逛", fallbackEn = "Browse")

        if (state.loading) {
            CenterHint(text = "", loading = true)
            return@Column
        }
        if (state.error != null) {
            CenterHint(text = state.error.orEmpty(), onRetry = viewModel::refresh)
            return@Column
        }

        LazyColumn(
            state = rememberRetainedLazyListState(
                "discover",
                itemCount = state.charts.size + 3,
            ),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 16.dp),
        ) {
            if (state.playlists.isNotEmpty()) {
                item { SectionTitle("推荐歌单") }
                item {
                    LazyRow(
                        state = rememberRetainedLazyListState(
                            "discover:playlists",
                            itemCount = state.playlists.size,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        itemsIndexed(
                            state.playlists,
                            key = { index, playlist -> "${playlist.id}#$index" },
                            contentType = { _, _ -> "playlistTile" },
                        ) { _, playlist ->
                            Box(Modifier.animateItem()) {
                            CoverTile(
                                title = playlist.name,
                                subtitle = playlist.playCount.takeIf { it > 0 }?.let { formatPlayCount(it) },
                                coverUrl = playlist.coverUrl,
                                onClick = { onOpenPlaylist(playlist.id) },
                            )
                            }
                        }
                    }
                }
            }

            if (state.charts.isNotEmpty()) {
                item { SectionTitle("排行榜") }
                itemsIndexed(
                    state.charts,
                    key = { index, chart -> "chart-${chart.id}#$index" },
                    contentType = { _, _ -> "chart" },
                ) { _, chart ->
                    Surface(
                        onClick = { onOpenPlaylist(chart.id) },
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
                        modifier = Modifier.animateItem().padding(horizontal = 16.dp, vertical = 4.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CoverImage(
                                model = chart.coverUrl,
                                contentDescription = null,
                                modifier = Modifier.size(44.dp),
                                shape = RoundedCornerShape(10.dp),
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = chart.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (!chart.updateFrequency.isNullOrBlank()) {
                                    Text(
                                        text = chart.updateFrequency.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 2.dp),
    )
}

/** 播放量：3.4 亿这种数字直接摆出来没人读得懂 */
private fun formatPlayCount(count: Long): String = when {
    count >= 100_000_000 -> "${count / 100_000_000} 亿"
    count >= 10_000 -> "${count / 10_000} 万"
    else -> count.toString()
}
