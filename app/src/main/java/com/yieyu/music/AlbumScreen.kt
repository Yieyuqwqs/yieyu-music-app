package com.yieyu.music

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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

@Composable
fun AlbumRoute(
    onBack: () -> Unit,
    onOpenArtist: (platform: String, id: String?, name: String?) -> Unit = { _, _, _ -> },
    onOpenAlbum: (com.yieyu.core.domain.model.Song) -> Unit = {},
    onOpenArtistSong: (com.yieyu.core.domain.model.Song) -> Unit = {},
    viewModel: AlbumViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val downloadQuality by viewModel.downloadQuality.collectAsStateWithLifecycle()
    val album = state.album
    val nowPlaying = rememberNowPlaying(viewModel.playbackState)
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var actionSong by remember { mutableStateOf<Song?>(null) }

    SnackbarMessageEffect(state.message, state.messageSeq, snackbarHostState, viewModel::consumeMessage)

    // 取消收藏给撤销机会（收藏是顺手点的，误删了要能找回来）
    fun toggleFavoriteWithUndo(song: Song) = scope.toggleFavoriteWithUndo(
        snackbarHostState, song, song.identityKey() in state.favoriteKeys, viewModel::toggleFavorite,
    )

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize()) {
        SimpleTopBar(
            title = album?.name ?: "专辑",
            onBack = onBack,
            actions = {
                album?.takeIf { it.songs.isNotEmpty() }?.let { _ ->
                    IconButton(onClick = { viewModel.downloadAll() }) {
                        Icon(Icons.Filled.Download, contentDescription = "下载全部")
                    }
                    IconButton(onClick = { viewModel.playAll() }) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = "播放全部")
                    }
                }
            },
        )

        state.loading.takeIf { it }?.let { _ ->
            CenterHint(text = "", loading = true)
            return@Column
        }
        album ?: run {
            CenterHint(text = state.error ?: "专辑不存在", onRetry = viewModel::load)
            return@Column
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoverImage(
                model = album.coverUrl,
                contentDescription = null,
                modifier = Modifier.size(84.dp),
                shape = RoundedCornerShape(14.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = album.artist.orEmpty().ifBlank { "未知歌手" },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                        .takeIf { album.artist.isNullOrBlank() }
                        ?: MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.takeIf { album.artist.isNullOrBlank() }
                        ?: Modifier.clickable {
                            onOpenArtist(album.source.apiValue, album.artistId, album.artist)
                        },
                )
                Text(
                    text = listOfNotNull(album.publishYear, "${album.songs.size} 首").joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        album.songs.isEmpty().takeIf { it }?.let { _ ->
            CenterHint(text = "这张专辑没有可播放的曲目")
            return@Column
        }

        LazyColumn(
            state = rememberRetainedLazyListState(
                "album:${album.source.apiValue}:${album.id}:${album.name}",
                itemCount = album.songs.size,
            ),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(
                album.songs,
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
                    onOpenArtist = onOpenArtistSong,
                    onOpenAlbum = onOpenAlbum,
                    isFavorite = song.identityKey() in state.favoriteKeys,
                    onToggleFavorite = ::toggleFavoriteWithUndo,
                )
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
        onOpenArtist = onOpenArtistSong,
        onOpenAlbum = onOpenAlbum,
    )
}
