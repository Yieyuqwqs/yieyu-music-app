package com.yieyu.music

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.Song
import com.yieyu.core.ui.rememberRetainedLazyListState
import kotlinx.coroutines.launch

/**
 * 自建歌单详情页。
 *
 * 歌单内容不存副本，每次都从仓库快照里按 id 取：所以在这个页面删歌、改名、清空，
 * 返回上一级时看到的一定是同一份数据，不存在"两处不一致"。
 */
@Composable
fun PlaylistRoute(
    onBack: () -> Unit,
    onOpenArtist: (com.yieyu.core.domain.model.Song) -> Unit = {},
    onOpenAlbum: (com.yieyu.core.domain.model.Song) -> Unit = {},
    viewModel: PlaylistViewModel = hiltViewModel(),
) {
    val library by viewModel.snapshot.collectAsStateWithLifecycle()
    val playlistId by viewModel.playlistIdFlow.collectAsStateWithLifecycle()
    val downloadQuality by viewModel.downloadQuality.collectAsStateWithLifecycle()
    val playlist = library.playlists.firstOrNull { it.id == playlistId }
    val nowPlaying = rememberNowPlaying(viewModel.playbackState)
    val message by viewModel.message.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var actionSong by remember { mutableStateOf<Song?>(null) }

    SnackbarMessageEffect(message.text, message.seq, snackbarHostState, viewModel::consumeMessage)

    // 删歌/取消收藏都给撤销：顺手点错了能找回来（删歌撤销后位置变到末尾）
    fun removeWithUndo(song: Song) {
        viewModel.remove(song)
        scope.showUndoSnackbar(snackbarHostState, "已从歌单移除「${song.title}」") {
            viewModel.restore(song)
        }
    }

    fun toggleFavoriteWithUndo(song: Song) {
        val wasFavorite = library.favorites.any { it.identityKey() == song.identityKey() }
        viewModel.toggleFavorite(song)
        if (wasFavorite) {
            scope.showUndoSnackbar(snackbarHostState, "已取消收藏「${song.title}」") {
                viewModel.toggleFavorite(song)
            }
        }
    }

    var showRename by rememberSaveable { mutableStateOf(false) }
    var showMenu by rememberSaveable { mutableStateOf(false) }
    var showDeleteConfirm by rememberSaveable { mutableStateOf(false) }
    var showShare by rememberSaveable { mutableStateOf(false) }

    if (playlist == null) {
        Column(Modifier.fillMaxSize()) {
            BackHeader(onBack = onBack, title = "歌单")
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text(
                    text = "歌单不存在或已被删除",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = playlist.name,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${playlist.songs.size} 首",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = { viewModel.downloadAll(playlist.songs) }) {
                Icon(Icons.Filled.Download, contentDescription = "下载全部")
            }
            IconButton(onClick = { viewModel.playAll(playlist.songs) }) {
                Icon(Icons.Filled.PlayArrow, contentDescription = "播放全部")
            }
            IconButton(onClick = { showMenu = true }) {
                Icon(Icons.Filled.MoreVert, contentDescription = "更多")
            }
        }

        if (playlist.songs.isEmpty()) {
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text(
                    text = "空歌单：在「最近播放」里点右侧图标加歌",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                state = rememberRetainedLazyListState(
                    "playlist:${playlist.id}",
                    itemCount = playlist.songs.size,
                ),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(
                    playlist.songs,
                    key = { index, song -> "${song.id}#$index" },
                ) { _, song ->
                    SongLine(
                        song = song,
                        onClick = { viewModel.play(playlist.songs, song) },
                        onClickMore = { actionSong = song },
                        highlighted = nowPlaying.highlighted(song),
                        buffering = nowPlaying.buffering(song),
                        modifier = Modifier.animateItem(),
                        onOpenArtist = onOpenArtist,
                        onOpenAlbum = onOpenAlbum,
                        // 行尾已有删除+⋯，不再加红心挤标题；收藏走菜单
                        trailing = {
                            IconButton(
                                onClick = { removeWithUndo(song) },
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Delete,
                                    contentDescription = "从歌单移除",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        },
                    )
                }
            }
        }
    }
    SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp, vertical = 12.dp),
    )
    }

    SongActionsHost(
        song = actionSong,
        isFavorite = actionSong?.let { song ->
            library.favorites.any { it.identityKey() == song.identityKey() }
        } ?: false,
        onDismiss = { actionSong = null },
        onPlayNext = viewModel::playNext,
        onEnqueue = viewModel::enqueue,
        onToggleFavorite = ::toggleFavoriteWithUndo,
        onDownload = viewModel::download,
        downloadQuality = downloadQuality,
        onOpenArtist = onOpenArtist,
        onOpenAlbum = onOpenAlbum,
    )

    if (showMenu) {
        AlertDialog(
            onDismissRequest = { showMenu = false },
            title = { Text(playlist.name) },
            text = {
                Column {
                    TextButton(onClick = {
                        showMenu = false
                        showShare = true
                    }) { Text("分享码 / 二维码") }
                    TextButton(onClick = {
                        showMenu = false
                        showRename = true
                    }) {
                        Icon(
                            Icons.Filled.Edit,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("重命名")
                    }
                    TextButton(onClick = {
                        showMenu = false
                        showDeleteConfirm = true
                    }) {
                        Text("删除歌单", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showMenu = false }) { Text("取消") }
            },
        )
    }

    if (showShare) {
        PlaylistShareDialog(
            playlist = playlist,
            onDismiss = { showShare = false },
            onMessage = { text ->
                scope.launch {
                    snackbarHostState.showSnackbar(text)
                }
            },
        )
    }

    if (showRename) {
        NameInputDialog(
            title = "重命名歌单",
            initial = playlist.name,
            confirmLabel = "保存",
            onDismiss = { showRename = false },
            onConfirm = { name ->
                showRename = false
                viewModel.rename(name)
            },
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("删除这个歌单？") },
            text = { Text("只删歌单本身，不会删除收藏，也不会删除已下载的文件。") },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    viewModel.delete()
                    onBack()
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun BackHeader(onBack: () -> Unit, title: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
        }
        Text(text = title, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(0.dp))
    }
}
