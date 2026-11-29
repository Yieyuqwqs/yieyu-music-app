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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import kotlinx.coroutines.delay

/**
 * 歌单页：我喜欢的 / 我的歌单 / 最近播放。
 *
 * 三块数据来自同一个 [LibraryViewModel.snapshot]，所以"在歌单里删掉一首歌，
 * 收藏里也立刻同步"这种事不需要手工刷新，是结构保证的。
 */
@Composable
fun LibraryRoute(
    onOpenPlaylist: (String) -> Unit,
    viewModel: LibraryViewModel = hiltViewModel(),
) {
    val playback by viewModel.state.collectAsStateWithLifecycle()
    val library by viewModel.snapshot.collectAsStateWithLifecycle()

    var showCreateDialog by remember { mutableStateOf(false) }
    var songForPlaylist by remember { mutableStateOf<Song?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    // 提示 2.5 秒自动消失，不打断操作
    LaunchedEffect(message) {
        if (message != null) {
            delay(2_500)
            message = null
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "歌单",
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f),
            )
        }

        if (message != null) {
            Text(
                text = message.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.padding(start = 20.dp, top = 2.dp),
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 12.dp),
        ) {
            // ---------- 我喜欢的 ----------
            item {
                SectionTitle("我喜欢的 · ${library.favorites.size} 首")
            }
            item {
                if (library.favorites.isEmpty()) {
                    EmptyHint("还没有收藏，播放页点红心即可")
                } else {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(library.favorites, key = { it.id }) { song ->
                            FavoriteChip(
                                song = song,
                                onClick = { viewModel.playFrom(library.favorites, song) },
                                onUnfavorite = { viewModel.toggleFavorite(song) },
                            )
                        }
                    }
                }
            }

            // ---------- 我的歌单 ----------
            item {
                SectionTitle("我的歌单 · ${library.playlists.size} 个")
            }
            item {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item(key = "__create__") {
                        CreatePlaylistCard { showCreateDialog = true }
                    }
                    items(library.playlists, key = { it.id }) { playlist ->
                        PlaylistCard(playlist) { onOpenPlaylist(playlist.id) }
                    }
                }
            }

            // ---------- 最近播放 ----------
            item {
                SectionTitle("最近播放 · ${library.recents.size} 首")
            }
            if (library.recents.isEmpty()) {
                item { EmptyHint("还没有播放记录，去搜索页点一首") }
            } else {
                val recentSongs = library.recents.map { it.song }
                itemsIndexed(library.recents, key = { index, record -> "${record.song.id}#$index" }) { _, record ->
                    val song = record.song
                    val isCurrent = playback.currentSong?.id == song.id
                    SongRow(
                        song = song,
                        highlighted = isCurrent,
                        onClick = { viewModel.playFrom(recentSongs, song) },
                        trailing = {
                            IconButton(
                                onClick = { songForPlaylist = song },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.PlaylistAdd,
                                    contentDescription = "加入歌单",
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

    if (showCreateDialog) {
        NameInputDialog(
            title = "新建歌单",
            initial = "",
            confirmLabel = "创建",
            onDismiss = { showCreateDialog = false },
            onConfirm = { name ->
                showCreateDialog = false
                message = if (viewModel.createPlaylist(name)) "已创建「${name.trim()}」" else "名字不能为空"
            },
        )
    }

    val target = songForPlaylist
    if (target != null) {
        AddToPlaylistDialog(
            song = target,
            playlists = library.playlists,
            onDismiss = { songForPlaylist = null },
            onPick = { playlist ->
                songForPlaylist = null
                val ok = viewModel.addToPlaylist(playlist.id, target)
                message = if (ok) "已加入「${playlist.name}」" else "这首已经在「${playlist.name}」里了"
            },
            onCreate = { name ->
                val created = viewModel.createPlaylist(name)
                songForPlaylist = null
                message = if (created) "已新建并加入「${name.trim()}」" else "名字不能为空"
            },
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 2.dp),
    )
}

@Composable
private fun EmptyHint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, top = 6.dp, bottom = 6.dp),
    )
}

@Composable
private fun FavoriteChip(song: Song, onClick: () -> Unit, onUnfavorite: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = Color.White.copy(alpha = 0.72f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AsyncImage(
                model = song.coverUrl,
                contentDescription = null,
                modifier = Modifier.size(34.dp).clip(RoundedCornerShape(8.dp)),
                contentScale = ContentScale.Crop,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = song.title,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.width(110.dp),
            )
            IconButton(onClick = onUnfavorite, modifier = Modifier.size(28.dp)) {
                Icon(
                    imageVector = Icons.Filled.Favorite,
                    contentDescription = "取消收藏",
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun CreatePlaylistCard(onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = Color.White.copy(alpha = 0.5f),
    ) {
        Column(
            modifier = Modifier.size(width = 104.dp, height = 116.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = Icons.Filled.Add,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(26.dp),
            )
            Spacer(Modifier.height(6.dp))
            Text("新建歌单", style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun PlaylistCard(playlist: UserPlaylist, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = Color.White.copy(alpha = 0.72f),
    ) {
        Column(Modifier.size(width = 104.dp, height = 116.dp)) {
            AsyncImage(
                model = playlist.coverUrl,
                contentDescription = null,
                modifier = Modifier.fillMaxWidth().height(80.dp),
                contentScale = ContentScale.Crop,
            )
            Text(
                text = playlist.name,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 6.dp),
            )
            Text(
                text = "${playlist.songs.size} 首",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp, end = 8.dp),
            )
        }
    }
}

@Composable
private fun SongRow(
    song: Song,
    highlighted: Boolean,
    onClick: () -> Unit,
    trailing: @Composable () -> Unit = {},
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = Color.White.copy(alpha = if (highlighted) 0.92f else 0.6f),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AsyncImage(
                model = song.coverUrl,
                contentDescription = null,
                modifier = Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)),
                contentScale = ContentScale.Crop,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = song.title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (highlighted) {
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
            trailing()
        }
    }
}

@Composable
internal fun NameInputDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                label = { Text("歌单名") },
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun AddToPlaylistDialog(
    song: Song,
    playlists: List<UserPlaylist>,
    onDismiss: () -> Unit,
    onPick: (UserPlaylist) -> Unit,
    onCreate: (String) -> Unit,
) {
    var creating by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("加入歌单") },
        text = {
            Column {
                Text(
                    text = song.title,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(8.dp))
                if (playlists.isEmpty() && !creating) {
                    Text(
                        text = "还没有歌单，先建一个",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                playlists.take(8).forEach { playlist ->
                    TextButton(onClick = { onPick(playlist) }) {
                        Text("${playlist.name} · ${playlist.songs.size} 首")
                    }
                }
                if (creating) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        singleLine = true,
                        label = { Text("新歌单名") },
                    )
                }
            }
        },
        confirmButton = {
            if (creating) {
                TextButton(onClick = { onCreate(newName) }) { Text("创建并加入") }
            } else {
                TextButton(onClick = { creating = true }) { Text("新建歌单") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
