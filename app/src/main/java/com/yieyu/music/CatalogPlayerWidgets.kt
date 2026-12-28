package com.yieyu.music

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPart
import com.yieyu.core.domain.util.CrossSourceCandidate
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.player.PlaybackState
import com.yieyu.core.ui.NowPlaying
import com.yieyu.core.ui.SongActionsSheet
import com.yieyu.core.ui.identityKey
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// 播放状态相关的目录接线：认 core:player 的 PlaybackState，不进 core:ui（R6）。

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

