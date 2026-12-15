package com.yieyu.music

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPart
import com.yieyu.core.domain.util.CrossSourceCandidate
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.player.PlaybackState
import com.yieyu.core.ui.ArtistAlbumText
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.SongActionsSheet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.yieyu.core.ui.highlightCombinedClickable

/** 目录类页面（发现 / 歌单 / 专辑 / 歌手）共用的几个小部件。抽出来的理由很实际：四个页面的行样式必须完全一致，
 * 各写一遍迟早会飘（右一个小圆角、左一个字号），而这类不一致用户一眼就能看出来。 */

/** 歌曲身份键：同 id 不同平台是两首歌，收藏/高亮/去重都按这个比 */
internal fun Song.identityKey(): String = "${source.name}:$id"

/** 列表高亮只需要「当前是哪首 + 在不在播 + 在不在缓冲」三件事。 */
internal data class NowPlaying(
    val key: String? = null,
    /** isPlaying || playWhenReady：缓冲/焦点暂停时也算「正在播这首」 */
    val active: Boolean = false,
    val buffering: Boolean = false,
) {
    fun isCurrent(song: Song): Boolean = key != null && key == song.identityKey()
    fun highlighted(song: Song): Boolean = isCurrent(song) && active
    fun buffering(song: Song): Boolean = isCurrent(song) && buffering
}

@Composable
internal fun rememberNowPlaying(playbackState: StateFlow<PlaybackState>): NowPlaying {
    val flow = remember(playbackState) {
        playbackState.map { state ->
            NowPlaying(
                key = state.currentSong?.identityKey(),
                active = state.isPlaying || state.playWhenReady,
                buffering = state.isBuffering,
            )
        }.distinctUntilChanged()
    }
    val nowPlaying by flow.collectAsStateWithLifecycle(NowPlaying())
    return nowPlaying
}

/** [SongActionsSheet] 的接线助手：各列表只管「哪首歌的菜单开着」，回调统一是 (Song) -> Unit，
 * 这里适配成 sheet 的无参回调；传 null 的项不显示。 */
@Composable
internal fun SongActionsHost(
    song: Song?,
    isFavorite: Boolean,
    onDismiss: () -> Unit,
    onPlayNext: ((Song) -> Unit)? = null,
    onEnqueue: ((Song) -> Unit)? = null,
    onToggleFavorite: ((Song) -> Unit)? = null,
    /** 菜单里选完音质才回调（歌曲 + 所选档位）；null 不显示下载 */
    onDownload: ((Song, com.yieyu.core.domain.model.AudioQuality) -> Unit)? = null,
    /** 上次选择的下载音质，菜单音质板块默认高亮它 */
    downloadQuality: com.yieyu.core.domain.model.AudioQuality? = null,
    onOpenArtist: ((Song) -> Unit)? = null,
    onOpenAlbum: ((Song) -> Unit)? = null,
    /** 列表专属移除（如最近播放）；null 不显示 */
    onRemove: ((Song) -> Unit)? = null,
    removeLabel: String = "移除",
) {
    // 分P/换源接线各列表共用；无条件取 VM 保证组合调用顺序稳定
    val partsViewModel: SongPartsViewModel =
        androidx.hilt.navigation.compose.hiltViewModel()
    val crossSourceViewModel: CrossSourceViewModel =
        androidx.hilt.navigation.compose.hiltViewModel()
    song ?: return
    val isBilibili = song.source == com.yieyu.core.domain.repository.MusicPlatform.BILIBILI
    SongActionsSheet(
        song = song,
        isFavorite = isFavorite,
        onDismiss = onDismiss,
        onPlayNext = onPlayNext?.let { action -> { action(song) } },
        onEnqueue = onEnqueue?.let { action -> { action(song) } },
        onToggleFavorite = onToggleFavorite?.let { action -> { action(song) } },
        onDownload = onDownload?.let { action -> { quality -> action(song, quality) } },
        downloadQuality = downloadQuality,
        onOpenArtist = onOpenArtist?.let { action -> { action(song) } },
        onOpenAlbum = onOpenAlbum?.let { action -> { action(song) } },
        onRemove = onRemove?.let { action -> { action(song) } },
        removeLabel = removeLabel,
        // 分P/换源回调表：下标 = 该来源可用 asBit（0 不显示 / 1 接上）
        onLoadParts = listOf<(suspend () -> List<SongPart>)?>(
            null,
            { partsViewModel.parts(song) },
        )[isBilibili.asBit()],
        onPlayPart = listOf<((SongPart, List<SongPart>) -> Unit)?>(
            null,
            partsViewModel::playPart,
        )[isBilibili.asBit()],
        onLoadCrossSource = listOf<(suspend () -> List<CrossSourceCandidate>)?>(
            null,
            { crossSourceViewModel.candidates(song) },
        )[CrossSourceViewModel.canCrossSource(song).asBit()],
        onPlayCrossSource = listOf<((CrossSourceCandidate) -> Unit)?>(
            null,
            { candidate -> crossSourceViewModel.playCandidate(song, candidate) },
        )[CrossSourceViewModel.canCrossSource(song).asBit()],
    )
}

@Composable
internal fun SimpleTopBar(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable () -> Unit = {},
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        actions()
    }
}

/** 一行的歌曲条目（目录页统一用这个）。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SongLine(
    song: Song,
    onClick: () -> Unit,
    onClickMore: (() -> Unit)? = null,
    highlighted: Boolean = false,
    modifier: Modifier = Modifier,
    /** 点歌手名进歌手页；null 表示不可点（不给假入口） */
    onOpenArtist: ((Song) -> Unit)? = null,
    /** 点专辑名进专辑页；null 表示不可点 */
    onOpenAlbum: ((Song) -> Unit)? = null,
    isFavorite: Boolean = false,
    onToggleFavorite: ((Song) -> Unit)? = null,
    buffering: Boolean = false,
    /** 行尾额外按钮（如歌单页的删除、最近播放的加入歌单），排在 ⋯ 之后 */
    trailing: (@Composable () -> Unit)? = null,
    /** 多选模式的长按（进入多选）；非 null 时长按走它而不是 ⋯ 菜单 */
    onLongClick: (() -> Unit)? = null,
    /** 多选选中态；null = 不在多选模式（不画勾选框） */
    selected: Boolean? = null,
) {
    val haptics = LocalHapticFeedback.current
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface.copy(
            alpha = listOf(0.82f, 0.92f)[highlighted.asBit()],
        ),
        modifier = modifier.highlightCombinedClickable(shape = RoundedCornerShape(16.dp),
            onClick = onClick,
            onLongClick = (onLongClick ?: onClickMore)?.let { action ->
                {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    action()
                }
            },
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            selected?.let { selected ->
                androidx.compose.material3.Checkbox(
                    checked = selected,
                    onCheckedChange = { onClick() },
                )
            }
            Box {
                CoverImage(
                    model = song.coverUrl,
                    contentDescription = null,
                    modifier = Modifier.size(44.dp),
                    shape = RoundedCornerShape(10.dp),
                )
                buffering.takeIf { it }?.let {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .size(16.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = song.title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = listOf(
                        MaterialTheme.colorScheme.onSurface,
                        MaterialTheme.colorScheme.primary,
                    )[highlighted.asBit()],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    // 只让正在播的那行跑马灯：全列表一起滚既吵又费电
                    modifier = listOf<Modifier>(
                        Modifier,
                        Modifier.basicMarquee(),
                    )[highlighted.asBit()],
                )
                ArtistAlbumText(
                    song = song,
                    onOpenArtist = onOpenArtist,
                    onOpenAlbum = onOpenAlbum,
                )
            }
            onToggleFavorite?.let { onToggleFavorite ->
                IconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onToggleFavorite(song)
                    },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        // 收藏图标/文案/颜色表：下标 = 已收藏 asBit
                        imageVector = listOf(
                            Icons.Filled.FavoriteBorder,
                            Icons.Filled.Favorite,
                        )[isFavorite.asBit()],
                        contentDescription = listOf("收藏", "取消收藏")[
                            isFavorite.asBit()
                        ],
                        tint = listOf(
                            MaterialTheme.colorScheme.onSurfaceVariant,
                            Color(0xFFFF6B8A),
                        )[isFavorite.asBit()],
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            onClickMore?.let { onClickMore ->
                IconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onClickMore()
                    },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = "更多操作",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            trailing?.invoke()
        }
    }
}

/** 居中提示（加载中 / 空 / 出错三态都用它，避免每页各写一套） */
@Composable
internal fun CenterHint(text: String, loading: Boolean = false, onRetry: (() -> Unit)? = null) {
    Box(Modifier.fillMaxSize(), Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            loading.takeIf { it }?.let {
                CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
            }
            loading.takeUnless { it }?.let {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                onRetry?.let { onRetry ->
                    Spacer(Modifier.size(6.dp))
                    Surface(
                        onClick = onRetry,
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                    ) {
                        Text(
                            text = "重试",
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

/** 封面方块 + 名字 + 副标题（歌单/专辑/榜单通用） */
@Composable
internal fun CoverTile(
    title: String,
    subtitle: String?,
    coverUrl: String?,
    width: Int = 116,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
        modifier = Modifier.width(width.dp),
    ) {
        Column {
            CoverImage(
                model = coverUrl,
                contentDescription = null,
                modifier = Modifier.fillMaxWidth().height(width.dp),
                shape = RoundedCornerShape(0.dp),
            )
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 6.dp),
            )
            subtitle?.takeIf { it.isNotBlank() }?.let { shown ->
                Text(
                    text = shown,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
                )
            }
        }
    }
}

/** VM 的 message/messageSeq -> Snackbar：展示完才 consume，
 * 序号作 key 保证同文案连发两次也能再弹一次。 */
@Composable
internal fun SnackbarMessageEffect(
    message: String?,
    seq: Long,
    hostState: SnackbarHostState,
    onConsume: (Long) -> Unit,
) {
    LaunchedEffect(seq) {
        message?.let { message ->
            hostState.showSnackbar(message)
            onConsume(seq)
        }
    }
}

/** 破坏性操作后的撤销条：点了「撤销」才执行 [onUndo]，超时自动消失 */
internal fun CoroutineScope.showUndoSnackbar(
    hostState: SnackbarHostState,
    text: String,
    onUndo: () -> Unit,
) {
    launch {
        val result = hostState.showSnackbar(
            message = text,
            actionLabel = "撤销",
            duration = SnackbarDuration.Short,
        )
        (result == SnackbarResult.ActionPerformed).takeIf { it }
            ?.let { onUndo() }
    }
}

/** 列表分区标题（大）：歌手 / 发现页共用。名带 Catalog 前缀避开各页私有的 SectionTitle */
@Composable
internal fun CatalogSectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 2.dp),
    )
}

/** 列表分区标题（小）：统计 / 场景页共用 */
@Composable
internal fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 2.dp),
    )
}

/** 收藏切换 + 取消收藏时的撤销条（目录类页面共用）。[wasFavorite] 必须在切换前由调用方按自己的状态源判定，
 * 切换后就判不准了。 */
internal fun CoroutineScope.toggleFavoriteWithUndo(
    hostState: SnackbarHostState,
    song: Song,
    wasFavorite: Boolean,
    toggle: (Song) -> Unit,
) {
    toggle(song)
    wasFavorite.takeIf { it }?.let {
        showUndoSnackbar(hostState, "已取消收藏「${song.title}」") { toggle(song) }
    }
}
