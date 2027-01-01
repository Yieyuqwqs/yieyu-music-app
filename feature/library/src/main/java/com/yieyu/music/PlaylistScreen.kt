package com.yieyu.music

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.offset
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.util.PlaylistCoverCrop
import com.yieyu.core.domain.util.SongSearchFilter
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.rememberRetainedLazyListState
import kotlinx.coroutines.launch
import com.yieyu.core.ui.identityKey
import com.yieyu.core.ui.SongLine
import com.yieyu.core.ui.SnackbarMessageEffect
import com.yieyu.core.ui.showUndoSnackbar
import com.yieyu.core.ui.toggleFavoriteWithUndo

/** 自建歌单详情页。歌单内容不存副本，每次都从仓库快照里按 id 取：所以在这个页面删歌、改名、清空，
 * 返回上一级时看到的一定是同一份数据，不存在"两处不一致"。 */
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
    // 多选：长按任意一行进入，点按切换，底部条批量操作
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selectedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showBatchPlaylist by rememberSaveable { mutableStateOf(false) }
    var showRemoveConfirm by rememberSaveable { mutableStateOf(false) }

    SnackbarMessageEffect(message.text, message.seq, snackbarHostState, viewModel::consumeMessage)

    // 删歌/取消收藏都给撤销：顺手点错了能找回来（删歌撤销后位置变到末尾）
    fun removeWithUndo(song: Song) {
        viewModel.remove(song)
        scope.showUndoSnackbar(snackbarHostState, "已从歌单移除「${song.title}」") {
            viewModel.restore(song)
        }
    }

    fun toggleFavoriteWithUndo(song: Song) = scope.toggleFavoriteWithUndo(
        snackbarHostState, song, library.favorites.any { it.identityKey() == song.identityKey() }, viewModel::toggleFavorite,
    )

    var showRename by rememberSaveable { mutableStateOf(false) }
    var cropBitmap by remember { mutableStateOf<Bitmap?>(null) }
    val context = LocalContext.current
    fun onCoverPicked(uri: android.net.Uri?) {
        uri ?: return
        scope.launch {
            val bitmap = viewModel.decodeCoverForCrop(uri)
            bitmap.takeIf { it == null }?.let {
                snackbarHostState.showSnackbar("这张图读不到或格式不支持，换一张 JPG/PNG 试试")
            }
            bitmap?.let { cropBitmap = it }
        }
    }
    val coverPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri -> onCoverPicked(uri) }
    val coverFallbackPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri -> onCoverPicked(uri) }
    fun pickCover() {
        // 选图动作表：下标 = 系统照片选择器可用 asBit
        listOf(
            { coverFallbackPicker.launch("image/*") },
            {
                coverPicker.launch(
                    PickVisualMediaRequest(
                        ActivityResultContracts.PickVisualMedia.ImageOnly,
                    ),
                )
            },
        )[
            ActivityResultContracts.PickVisualMedia
                .isPhotoPickerAvailable(context).asBit()
        ]()
    }
    var showMenu by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable(playlistId) { mutableStateOf("") }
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
            CoverImage(
                model = playlist.coverUrl,
                contentDescription = "${playlist.name}封面",
                modifier = Modifier.size(52.dp),
                shape = RoundedCornerShape(12.dp),
            )
            Spacer(Modifier.size(12.dp))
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

        playlist.songs.isEmpty().takeIf { it }?.let { _ ->
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text(
                    text = "空歌单：在「最近播放」里点右侧图标加歌",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } ?: run {
            val visibleSongs = SongSearchFilter.filter(playlist.songs, searchQuery)
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                singleLine = true,
                placeholder = { Text("搜索歌单里的歌") },
                trailingIcon = searchQuery.takeIf { it.isNotEmpty() }?.let {
                    {
                        TextButton(onClick = { searchQuery = "" }) { Text("清除") }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )
            searchQuery.takeIf { it.isNotBlank() }?.let {
                Text(
                    text = "找到 ${visibleSongs.size} 首",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            selecting.takeUnless { it }?.let {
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
            val aliveSelected = com.yieyu.core.domain.model.SongSelection
                .prune(selectedKeys, playlist.songs)
            LazyColumn(
                state = rememberRetainedLazyListState(
                    "playlist:${playlist.id}",
                    itemCount = playlist.songs.size,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(
                    visibleSongs,
                    key = { index, song -> "${song.id}#$index" },
                    contentType = { _, _ -> "song" },
                ) { _, song ->
                    SongLine(
                        song = song,
                        onClick = {
                            // 点按动作表：下标 = 多选中 asBit（0 播放 / 1 勾选）
                            listOf(
                                { viewModel.play(playlist.songs, song) },
                                {
                                    selectedKeys = com.yieyu.core.domain.model
                                        .SongSelection.toggle(aliveSelected, song)
                                },
                            )[selecting.asBit()]()
                        },
                        onClickMore = listOf<(() -> Unit)?>(
                            { actionSong = song },
                            null,
                        )[selecting.asBit()],
                        onLongClick = {
                            selecting.takeUnless { it }?.let {
                                selecting = true
                                selectedKeys = setOf(
                                    com.yieyu.core.domain.model
                                        .SongSelection.keyOf(song),
                                )
                            }
                        },
                        selected = (com.yieyu.core.domain.model.SongSelection
                            .keyOf(song) in aliveSelected)
                            .takeIf { selecting },
                        highlighted = nowPlaying.highlighted(song),
                        buffering = nowPlaying.buffering(song),
                        modifier = Modifier.animateItem(),
                        onOpenArtist = onOpenArtist.takeUnless { selecting },
                        onOpenAlbum = onOpenAlbum.takeUnless { selecting },
                        // 行尾已有删除+⋯，不再加红心挤标题；收藏走菜单
                        trailing = listOf<(@Composable () -> Unit)?>(
                            {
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
                            null,
                        )[selecting.asBit()],
                    )
                }
            }
            selecting.takeIf { it }?.let {
                val selectedSongs = com.yieyu.core.domain.model.SongSelection
                    .selectedSongs(playlist.songs, aliveSelected)
                SongSelectionBar(
                    selectedCount = aliveSelected.size,
                    totalCount = playlist.songs.size,
                    onSelectAll = {
                        selectedKeys = com.yieyu.core.domain.model
                            .SongSelection.selectAll(visibleSongs)
                    },
                    onCancel = {
                        selecting = false
                        selectedKeys = emptySet()
                    },
                ) {
                    TextButton(
                        onClick = { showRemoveConfirm = true },
                        enabled = selectedSongs.isNotEmpty(),
                    ) {
                        Text(
                            "移出歌单",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    TextButton(
                        onClick = { showBatchPlaylist = true },
                        enabled = selectedSongs.isNotEmpty(),
                    ) { Text("加入歌单") }
                    TextButton(
                        onClick = {
                            viewModel.downloadAll(selectedSongs)
                            selecting = false
                            selectedKeys = emptySet()
                        },
                        enabled = selectedSongs.isNotEmpty(),
                    ) { Text("下载") }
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

    showRemoveConfirm.takeIf { it }?.let {
        val selectedSongs = com.yieyu.core.domain.model.SongSelection
            .selectedSongs(
                playlist.songs,
                com.yieyu.core.domain.model.SongSelection
                    .prune(selectedKeys, playlist.songs),
            )
        AlertDialog(
            onDismissRequest = { showRemoveConfirm = false },
            title = { Text("移出歌单 ${selectedSongs.size} 首？") },
            text = { Text("只从这个歌单移除，收藏和已下载的文件不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    showRemoveConfirm = false
                    val removed = viewModel.removeAll(selectedSongs)
                    selecting = false
                    selectedKeys = emptySet()
                    scope.launch {
                        snackbarHostState.showSnackbar("已移出 $removed 首")
                    }
                }) {
                    Text("移出", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRemoveConfirm = false }) {
                    Text("算了")
                }
            },
        )
    }

    showBatchPlaylist.takeIf { it }?.let {
        val selectedSongs = com.yieyu.core.domain.model.SongSelection
            .selectedSongs(
                playlist.songs,
                com.yieyu.core.domain.model.SongSelection
                    .prune(selectedKeys, playlist.songs),
            )
        BatchAddToPlaylistDialog(
            songCount = selectedSongs.size,
            playlists = library.playlists.filter { it.id != playlist.id },
            onDismiss = { showBatchPlaylist = false },
            onPick = { target ->
                val added = viewModel.addAllToPlaylist(target.id, selectedSongs)
                showBatchPlaylist = false
                selecting = false
                selectedKeys = emptySet()
                scope.launch {
                    snackbarHostState.showSnackbar(
                        listOf(
                            "这些歌已经都在「${target.name}」里了",
                            "已把 $added 首加入「${target.name}」",
                        )[(added > 0).asBit()],
                    )
                }
            },
            onCreate = { name ->
                val added = viewModel.createPlaylistAndAddAll(
                    name,
                    selectedSongs,
                )
                showBatchPlaylist = false
                selecting = false
                selectedKeys = emptySet()
                scope.launch {
                    snackbarHostState.showSnackbar(
                        listOf(
                            "创建失败：名字不能为空或歌单数量已达上限",
                            "已新建「${name.trim()}」并加入 $added 首",
                        )[(added >= 0).asBit()],
                    )
                }
            },
        )
    }

    showMenu.takeIf { it }?.let {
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
                        pickCover()
                    }) { Text("更换封面") }
                    playlist.customCoverPath?.let {
                        TextButton(onClick = {
                            showMenu = false
                            viewModel.clearCover()
                        }) { Text("恢复默认封面") }
                    }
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

    showShare.takeIf { it }?.let {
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

    cropBitmap?.let { bitmap ->
        PlaylistCoverCropDialog(
            bitmap = bitmap,
            onDismiss = {
                cropBitmap = null
                bitmap.recycle()
            },
            onConfirm = { square ->
                cropBitmap = null
                viewModel.applyCover(bitmap, square)
            },
        )
    }

    showRename.takeIf { it }?.let {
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

    showDeleteConfirm.takeIf { it }?.let {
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

/** 歌单封面裁剪：正方形取景框，拖动移位、双指或滑杆缩放。偏移以「取景框边长的分数」存储，与实际像素无关；
 * 裁剪框数学在 domain（[PlaylistCoverCrop.square]），预览与落盘同一份计算。 */
@Composable
private fun PlaylistCoverCropDialog(
    bitmap: Bitmap,
    onDismiss: () -> Unit,
    onConfirm: (PlaylistCoverCrop.Square) -> Unit,
) {
    var zoom by remember { mutableStateOf(1f) }
    // 图片中心相对取景框中心的偏移（取景框边长为 1）
    var offsetFractionX by remember { mutableStateOf(0f) }
    var offsetFractionY by remember { mutableStateOf(0f) }
    val minEdge = minOf(bitmap.width, bitmap.height).toFloat()

    fun maxOffsetFraction(edge: Int): Float =
        ((edge * zoom / minEdge) - 1f) / 2f

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("裁剪封面") },
        text = {
            Column {
                BoxWithConstraints(
                    modifier = Modifier.fillMaxWidth().aspectRatio(1f),
                ) {
                    val frame = maxWidth.value
                    val displayW = frame * bitmap.width * zoom / minEdge
                    val displayH = frame * bitmap.height * zoom / minEdge
                    val clampedX = offsetFractionX.coerceIn(
                        -maxOffsetFraction(bitmap.width),
                        maxOffsetFraction(bitmap.width),
                    )
                    val clampedY = offsetFractionY.coerceIn(
                        -maxOffsetFraction(bitmap.height),
                        maxOffsetFraction(bitmap.height),
                    )
                    Box(
                        modifier = Modifier.fillMaxSize()
                            .clip(RoundedCornerShape(16.dp))
                            .pointerInput(bitmap) {
                                detectTransformGestures { _, pan, zoomChange, _ ->
                                    zoom = (zoom * zoomChange).coerceIn(1f, 3f)
                                    offsetFractionX += pan.x / size.width
                                    offsetFractionY += pan.y / size.height
                                }
                            },
                    ) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "封面预览",
                            contentScale = ContentScale.FillBounds,
                            modifier = Modifier
                                .size(width = displayW.dp, height = displayH.dp)
                                .offset(
                                    x = ((frame - displayW) / 2f + clampedX * frame).dp,
                                    y = ((frame - displayH) / 2f + clampedY * frame).dp,
                                ),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "拖动图片调整位置，双指或滑杆缩放",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = zoom,
                    onValueChange = { zoom = it },
                    valueRange = 1f..3f,
                )
                Text(
                    text = "封面图只存本机，不随备份走（和背景图一样）。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                fun panFraction(offset: Float, edge: Int): Float {
                    val max = maxOffsetFraction(edge)
                    // 拖右 = 取景左移，所以取负
                    return max.takeIf { it > 0f }
                        ?.let { (-offset / it).coerceIn(-1f, 1f) } ?: 0f
                }
                onConfirm(
                    PlaylistCoverCrop.square(
                        srcWidth = bitmap.width,
                        srcHeight = bitmap.height,
                        zoom = zoom,
                        panX = panFraction(offsetFractionX, bitmap.width),
                        panY = panFraction(offsetFractionY, bitmap.height),
                    ),
                )
            }) { Text("设为封面") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
