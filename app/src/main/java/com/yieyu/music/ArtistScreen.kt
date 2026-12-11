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
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.material.icons.filled.PlayArrow

@Composable
fun ArtistRoute(
    onBack: () -> Unit,
    onOpenAlbum: (com.yieyu.core.domain.model.AlbumSummary) -> Unit,
    onOpenArtistSong: (com.yieyu.core.domain.model.Song) -> Unit = {},
    onOpenAlbumSong: (com.yieyu.core.domain.model.Song) -> Unit = {},
    viewModel: ArtistViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val downloadQuality by viewModel.downloadQuality.collectAsStateWithLifecycle()
    val artist = state.artist
    val nowPlaying = rememberNowPlaying(viewModel.playbackState)
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var actionSong by remember { mutableStateOf<Song?>(null) }

    SnackbarMessageEffect(state.message, state.messageSeq, snackbarHostState, viewModel::consumeMessage)

    // 取消收藏给撤销机会（收藏是顺手点的，误删了要能找回来）
    fun toggleFavoriteWithUndo(song: Song) {
        val wasFavorite = song.identityKey() in state.favoriteKeys
        viewModel.toggleFavorite(song)
        if (wasFavorite) {
            scope.showUndoSnackbar(snackbarHostState, "已取消收藏「${song.title}」") {
                viewModel.toggleFavorite(song)
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize()) {
        SimpleTopBar(
            title = artist?.name ?: "歌手",
            onBack = onBack,
            actions = {
                if (artist != null && artist.hotSongs.isNotEmpty()) {
                    androidx.compose.material3.IconButton(onClick = { viewModel.playAll() }) {
                        androidx.compose.material3.Icon(
                            androidx.compose.material.icons.Icons.Filled.PlayArrow,
                            contentDescription = "播放全部",
                        )
                    }
                }
            },
        )

        if (state.loading) {
            CenterHint(text = "", loading = true)
            return@Column
        }
        if (artist == null) {
            CenterHint(text = state.error ?: "歌手不存在", onRetry = viewModel::load)
            return@Column
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoverImage(
                model = artist.avatarUrl,
                contentDescription = null,
                modifier = Modifier.size(72.dp),
                shape = CircleShape,
            )
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = artist.name,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = listOfNotNull(
                        artist.albumCount.takeIf { it > 0 }?.let { "$it 张专辑" },
                        artist.hotSongs.size.takeIf { it > 0 }?.let { "${it} 首热门" },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (artist.hotSongs.isEmpty() && artist.albums.isEmpty()) {
            CenterHint(text = "这位歌手暂时没有可展示的歌曲和专辑", onRetry = viewModel::load)
            return@Column
        }

        LazyColumn(
            state = rememberRetainedLazyListState(
                "artist:${artist.source.apiValue}:${artist.id}:${artist.name}",
                itemCount = artist.hotSongs.size + artist.albums.size + 3,
            ),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 16.dp),
        ) {
            if (artist.albums.isNotEmpty()) {
                item { SectionLabel("专辑") }
                item {
                    LazyRow(
                        state = rememberRetainedLazyListState(
                            "artist:${artist.source.apiValue}:${artist.id}:albums",
                            itemCount = artist.albums.size,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        itemsIndexed(
                            artist.albums,
                            key = { index, album -> "${album.id}#$index" },
                        ) { _, album ->
                            CoverTile(
                                title = album.name,
                                subtitle = album.publishYear,
                                coverUrl = album.coverUrl,
                                width = 104,
                                onClick = { onOpenAlbum(album) },
                            )
                        }
                    }
                }
            }

            if (artist.hotSongs.isNotEmpty()) {
                item { SectionLabel("热门歌曲") }
                itemsIndexed(
                    artist.hotSongs,
                    key = { index, song -> "${song.id}#$index" },
                ) { _, song ->
                    SongLine(
                        song = song,
                        onClick = { viewModel.play(song) },
                        onClickMore = { actionSong = song },
                        highlighted = nowPlaying.highlighted(song),
                        buffering = nowPlaying.buffering(song),
                        modifier = Modifier.animateItem().padding(horizontal = 16.dp, vertical = 4.dp),
                        onOpenArtist = onOpenArtistSong,
                        onOpenAlbum = onOpenAlbumSong,
                        isFavorite = song.identityKey() in state.favoriteKeys,
                        onToggleFavorite = ::toggleFavoriteWithUndo,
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
        isFavorite = actionSong?.identityKey()?.let { it in state.favoriteKeys } ?: false,
        onDismiss = { actionSong = null },
        onPlayNext = viewModel::playNext,
        onEnqueue = viewModel::enqueue,
        onToggleFavorite = ::toggleFavoriteWithUndo,
        onDownload = viewModel::download,
        downloadQuality = downloadQuality,
        onOpenArtist = onOpenArtistSong,
        onOpenAlbum = onOpenAlbumSong,
    )
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 2.dp),
    )
}
