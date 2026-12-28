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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.Song
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.rememberRetainedLazyListState
import com.yieyu.core.ui.identityKey
import com.yieyu.core.ui.SimpleTopBar
import com.yieyu.core.ui.SongLine
import com.yieyu.core.ui.CenterHint
import com.yieyu.core.ui.SnackbarMessageEffect
import com.yieyu.core.ui.toggleFavoriteWithUndo

/** 在线歌单详情。两个动作值得说明：「播放全部」用当前已加载的列表当队列，翻页后队列会变长（符合直觉）；
 * 「存进我的歌单」会先补齐剩余页再存，避免用户以为存了 200 首其实只有 50。 */
@Composable
fun OnlinePlaylistRoute(
    onBack: () -> Unit,
    onOpenArtist: (com.yieyu.core.domain.model.Song) -> Unit = {},
    onOpenAlbum: (com.yieyu.core.domain.model.Song) -> Unit = {},
    viewModel: OnlinePlaylistViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val downloadQuality by viewModel.downloadQuality.collectAsStateWithLifecycle()
    val nowPlaying = rememberNowPlaying(viewModel.playbackState)
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var actionSong by remember { mutableStateOf<Song?>(null) }

    // 提示走 Snackbar（以前是页内一行小字，很容易没看见）；序号为键，同文案连发也能再弹
    SnackbarMessageEffect(state.message, state.messageSeq, snackbarHostState, viewModel::consumeMessage)

    // 取消收藏给撤销机会
    fun toggleFavoriteWithUndo(song: Song) = scope.toggleFavoriteWithUndo(
        snackbarHostState, song, song.identityKey() in state.favoriteKeys, viewModel::toggleFavorite,
    )

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize()) {
        SimpleTopBar(
            title = state.header?.name ?: "歌单",
            onBack = onBack,
            actions = {
                state.songs.isNotEmpty().takeIf { it }?.let { _ ->
                    androidx.compose.material3.IconButton(onClick = { viewModel.downloadAll() }) {
                        Icon(Icons.Filled.Download, contentDescription = "下载全部")
                    }
                    androidx.compose.material3.IconButton(onClick = { viewModel.playAll() }) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = "播放全部")
                    }
                }
            },
        )

        state.loading.takeIf { it }?.let { _ ->
            CenterHint(text = "", loading = true)
            return@Column
        }
        state.error?.let { error ->
            CenterHint(text = error, onRetry = viewModel::load)
            return@Column
        }

        PlaylistHeader(
            coverUrl = state.header?.coverUrl,
            trackCount = state.header?.trackCount ?: state.songs.size,
            creator = state.header?.creator,
            saving = state.saving,
            onSave = viewModel::saveToLibrary,
        )

        state.songs.isEmpty().takeIf { it }?.let { _ ->
            CenterHint(text = "这个歌单还没有可播放的歌曲")
            return@Column
        }

        LazyColumn(
            state = rememberRetainedLazyListState(
                "online:${viewModel.playlistId}",
                itemCount = state.songs.size + (1.takeIf { state.hasMore } ?: 0),
            ),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(
                state.songs,
                key = { index, song -> "${song.id}#$index" },
                contentType = { _, _ -> "song" },
            ) { _, song ->
                SongLine(
                    song = song,
                    onClick = { viewModel.play(song) },
                    onClickMore = { actionSong = song },
                    highlighted = nowPlaying.highlighted(song),
                    buffering = nowPlaying.buffering(song),
                    modifier = Modifier.animateItem(),
                    onOpenArtist = onOpenArtist,
                    onOpenAlbum = onOpenAlbum,
                    isFavorite = song.identityKey() in state.favoriteKeys,
                    onToggleFavorite = ::toggleFavoriteWithUndo,
                )
            }
            state.hasMore.takeIf { it }?.let { _ ->
                item(key = "__more__") {
                    Surface(
                        onClick = viewModel::loadMore,
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.80f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "正在加载…".takeIf { state.loadingMore } ?: "加载更多（已 ${state.songs.size} 首）",
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(vertical = 12.dp).fillMaxWidth(),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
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

    SongActionsHost(
        song = actionSong,
        isFavorite = actionSong?.identityKey()?.let { it in state.favoriteKeys } ?: false,
        onDismiss = { actionSong = null },
        onPlayNext = viewModel::playNext,
        onEnqueue = viewModel::enqueue,
        onToggleFavorite = ::toggleFavoriteWithUndo,
        onDownload = viewModel::download,
        downloadQuality = downloadQuality,
        onOpenArtist = onOpenArtist,
        onOpenAlbum = onOpenAlbum,
    )
}

@Composable
private fun PlaylistHeader(
    coverUrl: String?,
    trackCount: Int,
    creator: String?,
    saving: Boolean,
    onSave: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverImage(
            model = coverUrl,
            contentDescription = null,
            modifier = Modifier.size(84.dp),
            shape = RoundedCornerShape(14.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = "$trackCount 首",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            creator.isNullOrBlank().takeUnless { it }?.let { _ ->
                Text(
                    text = "by $creator",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(6.dp))
            Surface(
                onClick = onSave,
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
            ) {
                Text(
                    text = "保存中…".takeIf { saving } ?: "存进我的歌单",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }
    }
}
