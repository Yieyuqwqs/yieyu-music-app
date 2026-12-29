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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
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
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.rememberRetainedLazyListState
import androidx.compose.material.icons.filled.PlayArrow
import com.yieyu.core.ui.identityKey
import com.yieyu.core.ui.SimpleTopBar
import com.yieyu.core.ui.SongLine
import com.yieyu.core.ui.CenterHint
import com.yieyu.core.ui.CoverTile
import com.yieyu.core.ui.SnackbarMessageEffect
import com.yieyu.core.ui.CatalogSectionTitle
import com.yieyu.core.ui.toggleFavoriteWithUndo

@Composable
fun ArtistRoute(
    onBack: () -> Unit,
    onOpenAlbum: (com.yieyu.core.domain.model.AlbumSummary) -> Unit,
    onOpenArtistSong: (com.yieyu.core.domain.model.Song) -> Unit = {},
    onOpenAlbumSong: (com.yieyu.core.domain.model.Song) -> Unit = {},
    /** 相似歌手点进：(平台 apiValue, 歌手 id, 歌手名) */
    onOpenSimilarArtist: (String, String?, String) -> Unit = { _, _, _ -> },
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
    fun toggleFavoriteWithUndo(song: Song) = scope.toggleFavoriteWithUndo(
        snackbarHostState, song, song.identityKey() in state.favoriteKeys, viewModel::toggleFavorite,
    )

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize()) {
        SimpleTopBar(
            title = artist?.name ?: "歌手",
            onBack = onBack,
            actions = {
                artist?.takeIf { it.hotSongs.isNotEmpty() }?.let {
                    androidx.compose.material3.IconButton(onClick = { viewModel.playAll() }) {
                        androidx.compose.material3.Icon(
                            androidx.compose.material.icons.Icons.Filled.PlayArrow,
                            contentDescription = "播放全部",
                        )
                    }
                }
            },
        )

        state.loading.takeIf { it }?.let { _ ->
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
                        artist.songCount.takeIf { it > 0 }?.let { "$it 首歌曲" }
                            ?: artist.hotSongs.size.takeIf { it > 0 }?.let { "${it} 首热门" },
                        artist.mvCount.takeIf { it > 0 }?.let { "$it 支 MV" },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                artist.aliases.isNotEmpty().takeIf { it }?.let {
                    Text(
                        text = "别名：${artist.aliases.joinToString(" / ")}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        (artist.hotSongs.isEmpty() && artist.albums.isEmpty() &&
            artist.briefDesc == null && artist.wikiSections.isEmpty()
            ).takeIf { it }?.let { _ ->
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
            // 百科小板块：平台真实数据，能拿多少展示多少；拿不到如实说
            item { CatalogSectionTitle("歌手百科") }
            item { ArtistWikiBlock(artist) }

            artist.similarArtists.isNotEmpty().takeIf { it }?.let {
                item { CatalogSectionTitle("相似歌手") }
                item {
                    Text(
                        text = "平台未公开相似歌手接口，这里按热门歌曲的合作关系列出相关歌手",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp),
                    )
                }
                item {
                    LazyRow(
                        state = rememberRetainedLazyListState(
                            "artist:${artist.source.apiValue}:${artist.id}:similar",
                            itemCount = artist.similarArtists.size,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        itemsIndexed(
                            artist.similarArtists,
                            key = { index, similar -> "${similar.id ?: similar.name}#$index" },
                            contentType = { _, _ -> "similarArtist" },
                        ) { _, similar ->
                            CoverTile(
                                title = similar.name,
                                subtitle = similar.relation,
                                coverUrl = similar.avatarUrl,
                                width = 96,
                                onClick = {
                                    onOpenSimilarArtist(
                                        similar.source.apiValue,
                                        similar.id,
                                        similar.name,
                                    )
                                },
                            )
                        }
                    }
                }
            }

            artist.similarArtists.isNotEmpty().takeIf { it }?.let {
                item { CatalogSectionTitle("合作关系图") }
                item {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        val graph = remember(artist) {
                            com.yieyu.core.domain.util.ArtistRelationGraph.fromSimilar(
                                centerName = artist.name,
                                centerId = artist.id.takeIf { it.isNotBlank() },
                                platform = artist.source,
                                similar = artist.similarArtists,
                            )
                        }
                        ArtistRelationGraphView(graph) { node ->
                            (node.name != artist.name).takeIf { it }?.let {
                                onOpenSimilarArtist(
                                    node.platform.apiValue,
                                    node.artistId,
                                    node.name,
                                )
                            }
                        }
                        Text(
                            text = "中心是${artist.name}，连线粗细按合作首数；" +
                                "依据是热门歌曲里的真实合作关系，点节点进歌手页。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }

            artist.albums.isNotEmpty().takeIf { it }?.let {
                item { CatalogSectionTitle("专辑") }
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
                            contentType = { _, _ -> "albumTile" },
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

            artist.hotSongs.isNotEmpty().takeIf { it }?.let {
                item { CatalogSectionTitle("热门歌曲") }
                itemsIndexed(
                    artist.hotSongs,
                    key = { index, song -> "${song.id}#$index" },
                    contentType = { _, _ -> "song" },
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

/** 百科块：简介（默认折叠 4 行，点按展开）+ 分节（主要成就/代表作品，点标题展开）。平台没给百科时如实标注，
 * 不拿热门曲凑假百科。 */
@Composable
private fun ArtistWikiBlock(artist: com.yieyu.core.domain.model.ArtistDetail) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)) {
        val brief = artist.briefDesc
        (brief == null && artist.wikiSections.isEmpty()).takeIf { it }?.let { _ ->
            Text(
                text = "${artist.source.label}暂未提供这位歌手的百科信息",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }
        brief?.let { brief ->
            var expanded by remember(artist.id, artist.name) { mutableStateOf(false) }
            Text(
                text = brief,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = listOf(4, Int.MAX_VALUE)[expanded.asBit()],
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
            )
            Text(
                text = listOf("展开简介", "收起简介")[expanded.asBit()],
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .clickable { expanded = !expanded },
            )
        }
        artist.wikiSections.forEach { section ->
          key(section.title) {
            var expanded by remember(artist.id, section.title) { mutableStateOf(false) }
            Text(
                text = "${section.title} ${listOf("▸", "▾")[expanded.asBit()]}",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
                    .clickable { expanded = !expanded },
            )
            expanded.takeIf { it }?.let {
                Text(
                    text = section.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
          }
        }
        Text(
            text = "资料来源：${artist.source.label}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}
