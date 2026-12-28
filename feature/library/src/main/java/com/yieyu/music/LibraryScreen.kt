package com.yieyu.music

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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayRecord
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.tr
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.input.ImeAction
import com.yieyu.core.ui.highlightCombinedClickable
import com.yieyu.core.ui.rememberRetainedLazyListState
import com.yieyu.core.ui.identityKey
import com.yieyu.core.ui.SongLine
import com.yieyu.core.ui.SnackbarMessageEffect
import com.yieyu.core.ui.showUndoSnackbar
import com.yieyu.core.ui.toggleFavoriteWithUndo
import com.yieyu.core.ui.AppPrefs

/** 歌单页：我喜欢的 / 我的歌单 / 最近播放。三块数据来自同一个 [LibraryViewModel.snapshot]，
 * 所以"在歌单里删掉一首歌，收藏里也立刻同步"这种事不需要手工刷新，是结构保证的。 */
@Composable
fun LibraryRoute(
    onOpenPlaylist: (String) -> Unit,
    onOpenArtist: (Song) -> Unit = {},
    onOpenAlbum: (Song) -> Unit = {},
    /** 关系图点节点进歌手页：(平台 apiValue, 歌手 id, 歌手名) */
    onOpenArtistByRef: (String, String?, String) -> Unit = { _, _, _ -> },
    /** 系统分享带进来的文本：打开导入板块预填，消费后回调清掉上游流 */
    sharedImportText: String? = null,
    onSharedImportConsumed: () -> Unit = {},
    externalPages: LibraryExternalPages = LibraryExternalPages(),
    viewModel: LibraryViewModel = hiltViewModel(),
    extrasViewModel: LibraryExtrasViewModel = hiltViewModel(),
) {
    // 只收集当前曲/播放/缓冲（map+distinct），position 跳动不再整页重组
    val nowPlaying = rememberNowPlaying(viewModel.playbackState)
    val library by viewModel.snapshot.collectAsStateWithLifecycle()
    val downloadQuality by viewModel.downloadQuality.collectAsStateWithLifecycle()
    // 收藏排序：选择持久化在 AppPrefs，播放次数来自听歌统计
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    val stats by viewModel.statsSnapshot.collectAsStateWithLifecycle()
    val sortedFavorites = remember(library.favorites, stats, appPrefs.favoriteSortMode) {
        val playCounts = stats.songs.associate {
            com.yieyu.core.domain.model.SongSelection.keyOf(it.song) to it.playCount
        }
        com.yieyu.core.domain.model.FavoriteSortLogic.sort(
            library.favorites,
            appPrefs.favoriteSortMode,
        ) { song ->
            playCounts[
                com.yieyu.core.domain.model.SongSelection.keyOf(song),
            ] ?: 0
        }
    }
    var showFavoritesPage by rememberSaveable { mutableStateOf(false) }

    var showCreateDialog by rememberSaveable { mutableStateOf(false) }
    var showClearRecentsConfirm by rememberSaveable { mutableStateOf(false) }
    // 只存歌曲身份（平台:id），进程回收后从快照里找回；存整个 Song 对象没法 saveable
    var songForPlaylistKey by rememberSaveable { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageSeq by remember { mutableLongStateOf(0L) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var actionSong by remember { mutableStateOf<Song?>(null) }
    // 资料库工具子页（统计/智能歌单/导入/备份）：在 Tab 内切换，不占底部导航
    var extraPage by rememberSaveable { mutableStateOf<String?>(null) }
    // 系统分享文本先落本地再消费上游流，免得清流后导入页还没组合就丢文本
    var pendingSharedText by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(sharedImportText) {
        sharedImportText.isNullOrBlank().takeUnless { it }?.let { _ ->
            pendingSharedText = sharedImportText
            extraPage = LibraryExtraPage.IMPORT.name
            onSharedImportConsumed()
        }
    }

    fun showMessage(text: String) {
        message = text
        messageSeq++
    }

    // 提示走 Snackbar（以前是页内一行小字）；序号为键，同文案连发也能再弹
    SnackbarMessageEffect(message, messageSeq, snackbarHostState) { message = null }

    // 取消收藏给撤销机会
    fun toggleFavoriteWithUndo(song: Song) = scope.toggleFavoriteWithUndo(
        snackbarHostState, song, library.favorites.any { it.identityKey() == song.identityKey() }, viewModel::toggleFavorite,
    )

    fun downloadWithMessage(song: Song, quality: AudioQuality) {
        showMessage(
            when (viewModel.download(song, quality)) {
                -1 -> "加入下载队列失败"
                0 -> "这首已经在下载队列里了"
                else -> "已加入下载队列（${quality.label}）"
            },
        )
    }

    // 最近播放单删：真删落盘（不回弹），给撤销且回到原位置
    fun removeRecentWithUndo(record: PlayRecord) {
        viewModel.removeRecent(record.song)
        scope.showUndoSnackbar(snackbarHostState, "已从最近播放移除「${record.song.title}」") {
            viewModel.restoreRecent(record)
        }
    }

    Box(Modifier.fillMaxSize()) {
    val currentExtraPage = LibraryExtraPage.entries.firstOrNull { it.name == extraPage }
    showFavoritesPage.takeIf { it }?.let { _ ->
        FavoritesPage(
            library = library,
            stats = stats,
            nowPlaying = nowPlaying,
            viewModel = viewModel,
            onBack = { showFavoritesPage = false },
            onMessage = { showMessage(it) },
            onOpenArtist = onOpenArtist,
            onOpenAlbum = onOpenAlbum,
        )
    } ?: currentExtraPage?.let { page ->
        LibraryExtraHost(
            page = page,
            viewModel = extrasViewModel,
            onClose = { extraPage = null },
            onMessage = { showMessage(it) },
            onOpenArtist = onOpenArtist,
            onOpenAlbum = onOpenAlbum,
            sharedImportText = pendingSharedText,
            onOpenPlaylist = onOpenPlaylist,
            onOpenArtistByRef = onOpenArtistByRef,
            externalPages = externalPages,
        )
    } ?: run {
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = tr("歌单", "Library"),
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f),
            )
        }

        LazyColumn(
            // 滚动位置按语义键保留：进歌单/歌手/专辑详情再返回不回顶部
            state = rememberRetainedLazyListState(
                "library",
                itemCount = library.recents.size + 6,
            ),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 12.dp),
        ) {
            // ---------- 我喜欢的 ----------
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionTitle(
                        "我喜欢的 · ${library.favorites.size} 首" +
                            " · ${appPrefs.favoriteSortMode.label}",
                        modifier = Modifier.weight(1f),
                    )
                    library.favorites.isNotEmpty().takeIf { it }?.let { _ ->
                        TextButton(onClick = { showFavoritesPage = true }) {
                            Text("排序 / 多选")
                        }
                    }
                }
            }
            item {
                library.favorites.isEmpty().takeIf { it }?.let { _ ->
                    EmptyHint("还没有收藏，播放页点红心即可")
                } ?: run {
                    LazyRow(
                        state = rememberRetainedLazyListState(
                            "library:favorites",
                            itemCount = sortedFavorites.size,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(
                            sortedFavorites,
                            key = { it.identityKey() },
                            contentType = { "favoriteChip" },
                        ) { song ->
                            FavoriteChip(
                                song = song,
                                highlighted = nowPlaying.highlighted(song),
                                onClick = { viewModel.playFrom(sortedFavorites, song) },
                                onLongClick = { actionSong = song },
                                onUnfavorite = { toggleFavoriteWithUndo(song) },
                                onOpenArtist = onOpenArtist,
                                onOpenAlbum = onOpenAlbum,
                                modifier = Modifier.animateItem(),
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
                    state = rememberRetainedLazyListState(
                        "library:playlists",
                        itemCount = library.playlists.size + 1,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item(key = "__create__") {
                        CreatePlaylistCard { showCreateDialog = true }
                    }
                    itemsIndexed(
                        library.playlists,
                        key = { index, playlist -> "${playlist.id}#$index" },
                        contentType = { _, _ -> "playlist" },
                    ) { _, playlist ->
                        Box(Modifier.animateItem()) {
                            PlaylistCard(playlist) { onOpenPlaylist(playlist.id) }
                        }
                    }
                }
            }

            // ---------- 资料库工具（统计/智能歌单/导入/备份） ----------
            item {
                LibraryToolsSection { page -> extraPage = page.name }
            }

            // ---------- 最近播放 ----------
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionTitle(
                        "最近播放 · ${library.recents.size} 首",
                        modifier = Modifier.weight(1f),
                    )
                    library.recents.isNotEmpty().takeIf { it }?.let { _ ->
                        TextButton(onClick = { showClearRecentsConfirm = true }) {
                            Text("清空")
                        }
                    }
                }
            }
            library.recents.isEmpty().takeIf { it }?.let { _ ->
                item {
                    EmptyHint("还没有播放记录，去搜索页点一首；听过的歌会出现在这里，左滑或长按可以移除")
                }
            } ?: run {
                val recentSongs = library.recents.map { it.song }
                // key 用复合身份键（平台+id）：左滑删除的状态绑在行上，
                // 用下标作 key 时删掉一行，下一行会继承已滑走的状态跟着消失
                items(
                    library.recents,
                    key = { record -> record.song.identityKey() },
                    contentType = { "recent" },
                ) { record ->
                    val song = record.song
                    val dismissState = rememberSwipeToDismissBoxState(
                        confirmValueChange = { value ->
                            (value == SwipeToDismissBoxValue.EndToStart).also { dismiss ->
                                dismiss.takeIf { it }?.let { _ ->
                                    removeRecentWithUndo(record)
                                }
                            }
                        },
                    )
                    SwipeToDismissBox(
                        state = dismissState,
                        enableDismissFromStartToEnd = false,
                        backgroundContent = {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.error.copy(alpha = 0.88f),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(horizontal = 20.dp),
                                    contentAlignment = Alignment.CenterEnd,
                                ) {
                                    Text(
                                        text = "移除",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onError,
                                    )
                                }
                            }
                        },
                        modifier = Modifier
                            .animateItem()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                    ) {
                        SongLine(
                            song = song,
                            highlighted = nowPlaying.highlighted(song),
                            buffering = nowPlaying.buffering(song),
                            onClick = { viewModel.playFrom(recentSongs, song) },
                            onClickMore = { actionSong = song },
                            onOpenArtist = onOpenArtist,
                            onOpenAlbum = onOpenAlbum,
                            trailing = {
                                IconButton(
                                    onClick = { songForPlaylistKey = song.identityKey() },
                                    modifier = Modifier.size(48.dp),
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
    }
    }
    SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp, vertical = 12.dp),
    )
    }

    // 长按/⋯ 菜单里也能移除最近播放；不在最近里的歌不给这个入口（点了没效果是假入口）
    val actionRecent = actionSong?.let { song ->
        library.recents.firstOrNull { it.song.identityKey() == song.identityKey() }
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
        onDownload = ::downloadWithMessage,
        downloadQuality = downloadQuality,
        onOpenArtist = onOpenArtist,
        onOpenAlbum = onOpenAlbum,
        onRemove = actionRecent?.let { record -> { _: Song -> removeRecentWithUndo(record) } },
        removeLabel = "从最近播放移除",
    )

    showClearRecentsConfirm.takeIf { it }?.let { _ ->
        AlertDialog(
            onDismissRequest = { showClearRecentsConfirm = false },
            title = { Text("清空最近播放？") },
            text = {
                Text("将移除全部 ${library.recents.size} 条播放记录，收藏和歌单不受影响。")
            },
            confirmButton = {
                TextButton(onClick = {
                    showClearRecentsConfirm = false
                    viewModel.clearRecents()
                    showMessage("最近播放已清空")
                }) { Text("清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showClearRecentsConfirm = false }) { Text("取消") }
            },
        )
    }

    showCreateDialog.takeIf { it }?.let { _ ->
        NameInputDialog(
            title = "新建歌单",
            initial = "",
            confirmLabel = "创建",
            onDismiss = { showCreateDialog = false },
            onConfirm = { name ->
                showCreateDialog = false
                showMessage(
                    "已创建「${name.trim()}」"
                        .takeIf { viewModel.createPlaylist(name) }
                        ?: "创建失败：名字不能为空或歌单数量已达上限",
                )
            },
        )
    }

    val target = songForPlaylistKey?.let { key ->
        library.recents.firstOrNull { "${it.song.source.name}:${it.song.id}" == key }?.song
            ?: library.favorites.firstOrNull { "${it.source.name}:${it.id}" == key }
            ?: library.playlists.firstNotNullOfOrNull { playlist ->
                playlist.songs.firstOrNull { "${it.source.name}:${it.id}" == key }
            }
    }
    target?.let { song ->
        AddToPlaylistDialog(
            song = song,
            playlists = library.playlists,
            onDismiss = { songForPlaylistKey = null },
            onPick = { playlist ->
                songForPlaylistKey = null
                val ok = viewModel.addToPlaylist(playlist.id, song)
                showMessage(
                    "已加入「${playlist.name}」".takeIf { ok } ?: "这首已经在「${playlist.name}」里了",
                )
            },
            onCreate = { name ->
                // 真的建了并加入才提示成功（以前只建不加，歌静默丢失）
                val ok = viewModel.createPlaylistAndAdd(name, song)
                songForPlaylistKey = null
                showMessage(
                    "已新建并加入「${name.trim()}」".takeIf { ok }
                        ?: "创建失败：名字不能为空或歌单数量已达上限",
                )
            },
        )
    }
}

@Composable
private fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = 20.dp, top = 14.dp, bottom = 2.dp),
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FavoriteChip(
    song: Song,
    highlighted: Boolean = false,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    onUnfavorite: () -> Unit,
    onOpenArtist: (Song) -> Unit = {},
    onOpenAlbum: (Song) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f.takeIf { highlighted } ?: 0.84f),
        modifier = modifier.highlightCombinedClickable(shape = RoundedCornerShape(14.dp),
            onClick = onClick,
            onLongClick = onLongClick?.let { longClick ->
                {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    longClick()
                }
            },
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoverImage(
                model = song.coverUrl,
                contentDescription = null,
                modifier = Modifier.size(34.dp),
                shape = RoundedCornerShape(8.dp),
            )
            Spacer(Modifier.width(8.dp))
            Column(Modifier.width(110.dp)) {
                Text(
                    text = song.title,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                        .takeIf { highlighted }
                        ?: MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.basicMarquee().takeIf { highlighted } ?: Modifier,
                )
                com.yieyu.core.ui.ArtistAlbumText(
                    song = song,
                    style = MaterialTheme.typography.labelSmall,
                    onOpenArtist = onOpenArtist,
                    onOpenAlbum = onOpenAlbum,
                )
            }
            // 视觉图标 16dp 不变，触控区恢复 48dp（以前 28dp 很容易点到整卡播放）
            IconButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onUnfavorite()
                },
                modifier = Modifier.size(48.dp),
            ) {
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
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.80f),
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
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
    ) {
        Column(Modifier.size(width = 104.dp, height = 116.dp)) {
            CoverImage(
                model = playlist.coverUrl,
                contentDescription = null,
                modifier = Modifier.fillMaxWidth().height(80.dp),
                shape = RoundedCornerShape(0.dp),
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
fun NameInputDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by rememberSaveable(initial) { mutableStateOf(initial) }
    val focusRequester = remember { FocusRequester() }
    // 打开就聚焦弹键盘，不用再点一下输入框
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(MAX_PLAYLIST_NAME_LENGTH) },
                singleLine = true,
                label = { Text("歌单名") },
                modifier = Modifier.focusRequester(focusRequester),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(
                    onDone = { text.isNotBlank().takeIf { it }?.let { _ -> onConfirm(text) } },
                ),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(text) },
                enabled = text.isNotBlank(),
            ) { Text(confirmLabel) }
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
    var creating by rememberSaveable { mutableStateOf(false) }
    var newName by rememberSaveable { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("加入歌单") },
        text = {
            Column(
                Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = song.title,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(8.dp))
                (playlists.isEmpty() && !creating).takeIf { it }?.let { _ ->
                    Text(
                        text = "还没有歌单，先建一个",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // 全部歌单都可选（以前只显示前 8 个，第 9 个起永远选不了），列表可滚动
                playlists.forEach { playlist ->
                    TextButton(onClick = { onPick(playlist) }) {
                        Text("${playlist.name} · ${playlist.songs.size} 首")
                    }
                }
                creating.takeIf { it }?.let { _ ->
                    val focusRequester = remember { FocusRequester() }
                    LaunchedEffect(Unit) { focusRequester.requestFocus() }
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it.take(MAX_PLAYLIST_NAME_LENGTH) },
                        singleLine = true,
                        label = { Text("新歌单名") },
                        modifier = Modifier.focusRequester(focusRequester),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = { newName.isNotBlank().takeIf { it }?.let { _ -> onCreate(newName) } },
                        ),
                    )
                }
            }
        },
        confirmButton = {
            creating.takeIf { it }?.let { _ ->
                TextButton(
                    onClick = { onCreate(newName) },
                    enabled = newName.isNotBlank(),
                ) { Text("创建并加入") }
            } ?: TextButton(onClick = { creating = true }) { Text("新建歌单") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

private const val MAX_PLAYLIST_NAME_LENGTH = 50
