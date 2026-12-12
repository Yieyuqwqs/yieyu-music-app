package com.yieyu.music

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.FavoriteSortLogic
import com.yieyu.core.domain.model.FavoriteSortMode
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongSelection
import com.yieyu.core.ui.rememberRetainedLazyListState

/**
 * 收藏子页（歌单页「我喜欢的 → 查看全部」点进来）：
 * 排序（收藏时间/歌名/歌手/播放次数/时长，选择持久化）+
 * 长按多选批量（取消收藏 / 加入歌单 / 下载）。
 *
 * 播放次数来自听歌统计的有效播放，没有记录的歌算 0 次如实排后面；
 * 收藏时间用列表顺序表达（新的在前），不编造时间戳。
 */
@Composable
internal fun FavoritesPage(
    library: LibrarySnapshot,
    stats: ListeningStatsSnapshot,
    nowPlaying: NowPlaying,
    viewModel: LibraryViewModel,
    onBack: () -> Unit,
    onMessage: (String) -> Unit,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
) {
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    val sortMode = appPrefs.favoriteSortMode

    val sorted = remember(library.favorites, stats, sortMode) {
        val playCounts = stats.songs.associate {
            SongSelection.keyOf(it.song) to it.playCount
        }
        FavoriteSortLogic.sort(library.favorites, sortMode) { song ->
            playCounts[SongSelection.keyOf(song)] ?: 0
        }
    }

    var selecting by rememberSaveable { mutableStateOf(false) }
    var selectedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    // 列表变化（删歌/排序）后选中集与现存取交集，不对幽灵歌曲动手
    val aliveSelected = remember(selectedKeys, sorted) {
        SongSelection.prune(selectedKeys, sorted)
    }
    val selectedSongs = SongSelection.selectedSongs(sorted, aliveSelected)

    var showBatchPlaylist by rememberSaveable { mutableStateOf(false) }
    var showUnfavoriteConfirm by rememberSaveable { mutableStateOf(false) }
    var actionSong by remember { mutableStateOf<Song?>(null) }
    val downloadQuality by viewModel.downloadQuality.collectAsStateWithLifecycle()

    fun exitSelecting() {
        selecting = false
        selectedKeys = emptySet()
    }

    // 系统返回与顶栏返回同层级：多选中先退出多选，否则回歌单页；
    // 没有它按返回会直接弹导航栈、跳过歌单页
    BackHandler {
        if (selecting) exitSelecting() else onBack()
    }

    Column(Modifier.fillMaxSize()) {
        SimpleTopBar(
            title = "我喜欢的 · ${library.favorites.size} 首",
            onBack = onBack,
        )
        // 排序小板块：横滑胶囊，选中即持久化
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(FavoriteSortMode.entries, key = { it.name }) { mode ->
                FilterChip(
                    selected = sortMode == mode,
                    onClick = {
                        AppPrefs.update { it.copy(favoriteSortMode = mode) }
                    },
                    label = { Text(mode.label) },
                )
            }
        }
        if (sortMode == FavoriteSortMode.PLAY_COUNT) {
            Text(
                text = "播放次数来自本机听歌统计（有效播放），没记录的歌算 0 次",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
            )
        }
        if (!selecting && sorted.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "长按任意一首进入多选",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { selecting = true }) {
                    Text("多选")
                }
            }
        }

        if (sorted.isEmpty()) {
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text(
                    text = "还没有收藏，播放页点红心即可",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                state = rememberRetainedLazyListState(
                    "library:favorites:all",
                    itemCount = sorted.size,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(sorted, key = { it.identityKey() }, contentType = { "song" }) { song ->
                    SongLine(
                        song = song,
                        highlighted = nowPlaying.highlighted(song),
                        buffering = nowPlaying.buffering(song),
                        modifier = Modifier.animateItem(),
                        onClick = {
                            if (selecting) {
                                selectedKeys =
                                    SongSelection.toggle(aliveSelected, song)
                            } else {
                                viewModel.playFrom(sorted, song)
                            }
                        },
                        onClickMore = if (selecting) {
                            null
                        } else {
                            { actionSong = song }
                        },
                        onLongClick = {
                            if (!selecting) {
                                selecting = true
                                selectedKeys = setOf(SongSelection.keyOf(song))
                            }
                        },
                        selected = if (selecting) {
                            SongSelection.keyOf(song) in aliveSelected
                        } else {
                            null
                        },
                        onOpenArtist = if (selecting) null else onOpenArtist,
                        onOpenAlbum = if (selecting) null else onOpenAlbum,
                    )
                }
            }
        }

        if (selecting) {
            SongSelectionBar(
                selectedCount = aliveSelected.size,
                totalCount = sorted.size,
                onSelectAll = {
                    selectedKeys = SongSelection.selectAll(sorted)
                },
                onCancel = { exitSelecting() },
            ) {
                TextButton(
                    onClick = { showUnfavoriteConfirm = true },
                    enabled = selectedSongs.isNotEmpty(),
                ) {
                    Text(
                        "取消收藏",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                TextButton(
                    onClick = { showBatchPlaylist = true },
                    enabled = selectedSongs.isNotEmpty(),
                ) { Text("加入歌单") }
                TextButton(
                    onClick = {
                        val added = viewModel.downloadAll(selectedSongs)
                        onMessage(
                            when {
                                added < 0 -> "加入下载队列失败"
                                added == 0 -> "这些歌已经在下载队列里了"
                                else -> "已加入下载队列 $added 首"
                            },
                        )
                        exitSelecting()
                    },
                    enabled = selectedSongs.isNotEmpty(),
                ) { Text("下载") }
            }
        }
    }

    SongActionsHost(
        song = actionSong,
        isFavorite = actionSong?.let { song ->
            library.favorites.any { it.identityKey() == song.identityKey() }
        } ?: false,
        onDismiss = { actionSong = null },
        onPlayNext = viewModel::playNext,
        onEnqueue = viewModel::enqueue,
        onToggleFavorite = { song ->
            viewModel.toggleFavorite(song)
            onMessage("已取消收藏「${song.title}」")
        },
        onDownload = { song, quality ->
            onMessage(
                when (viewModel.download(song, quality)) {
                    -1 -> "加入下载队列失败"
                    0 -> "这首已经在下载队列里了"
                    else -> "已加入下载队列（${quality.label}）"
                },
            )
        },
        downloadQuality = downloadQuality,
        onOpenArtist = onOpenArtist,
        onOpenAlbum = onOpenAlbum,
    )

    if (showUnfavoriteConfirm) {
        AlertDialog(
            onDismissRequest = { showUnfavoriteConfirm = false },
            title = { Text("取消收藏 ${selectedSongs.size} 首？") },
            text = { Text("只取消收藏，不删歌单里的歌，也不删已下载的文件。") },
            confirmButton = {
                TextButton(onClick = {
                    showUnfavoriteConfirm = false
                    val removed = viewModel.unfavoriteAll(selectedSongs)
                    onMessage("已取消收藏 $removed 首")
                    exitSelecting()
                }) {
                    Text("取消收藏", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showUnfavoriteConfirm = false }) {
                    Text("算了")
                }
            },
        )
    }

    if (showBatchPlaylist) {
        BatchAddToPlaylistDialog(
            songCount = selectedSongs.size,
            playlists = library.playlists,
            onDismiss = { showBatchPlaylist = false },
            onPick = { playlist ->
                val added = viewModel.addAllToPlaylist(
                    playlist.id,
                    selectedSongs,
                )
                showBatchPlaylist = false
                onMessage(
                    if (added > 0) {
                        "已把 $added 首加入「${playlist.name}」" +
                            if (added < selectedSongs.size) {
                                "（其余已在歌单里）"
                            } else {
                                ""
                            }
                    } else {
                        "这些歌已经都在「${playlist.name}」里了"
                    },
                )
                exitSelecting()
            },
            onCreate = { name ->
                val added = viewModel.createPlaylistAndAddAll(
                    name,
                    selectedSongs,
                )
                showBatchPlaylist = false
                onMessage(
                    if (added >= 0) {
                        "已新建「${name.trim()}」并加入 $added 首"
                    } else {
                        "创建失败：名字不能为空或歌单数量已达上限"
                    },
                )
                exitSelecting()
            },
        )
    }
}
