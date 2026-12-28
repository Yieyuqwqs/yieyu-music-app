package com.yieyu.feature.player.sections

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SpectrumStyle
import com.yieyu.core.ui.ArtistAlbumText
import com.yieyu.core.ui.LocalYieYuTokens
import kotlin.math.abs
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.pagerLayerTranslationX

@Composable
internal fun PagerPageLayer(
    side: PagerSide,
    showLyrics: Boolean,
    pageOffset: androidx.compose.runtime.State<Float>,
    pageWidthPx: androidx.compose.runtime.State<Int>,
    content: @Composable ColumnScope.() -> Unit,
) {
    val isCurrentPage = (side == PagerSide.LYRICS) == showLyrics
    Column(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                val width = pageWidthPx.value.toFloat().coerceAtLeast(1f)
                val offset = pageOffset.value
                val progress = (abs(offset) / width).coerceIn(0f, 1f)
                // 当前页随进度淡出缩小、邻页反之，线性插值一式
                alpha = 0.75f + 0.25f * progress +
                    isCurrentPage.compareTo(false) *
                    (0.25f - 0.5f * progress)
                val scale = 0.97f + 0.03f * progress +
                    isCurrentPage.compareTo(false) *
                    (0.03f - 0.06f * progress)
                // 横移含接缝补偿（见 pagerLayerTranslationX），
                // 缩放后的相邻边重合、落位恰为 0，不露边
                translationX = pagerLayerTranslationX(
                    sideIndex = side.ordinal,
                    currentIndex = showLyrics.compareTo(false),
                    offset = offset,
                    widthPx = width,
                    scale = scale,
                )
                scaleX = scale
                scaleY = scale
            },
        content = content,
    )
}

/** 封面模式底部控制：随分页进度淡出，翻页后高度收缩让歌词区长高 */
@Composable
internal fun CoverBottomControls(
    layout: PlayerLayoutMetrics,
    visible: Boolean,
    showLyrics: Boolean,
    pageOffset: androidx.compose.runtime.State<Float>,
    pageWidthPx: androidx.compose.runtime.State<Int>,
    state: PlayerUiState,
    positionState: androidx.compose.runtime.State<Long>,
    waveformFlow: StateFlow<com.yieyu.core.player.WaveformState>,
    onIntent: (PlayerIntent) -> Unit,
    onOpenQueue: () -> Unit,
    onVolume: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onMore: () -> Unit,
) {
    val song = state.song
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220)) + expandVertically(tween(240)),
        exit = fadeOut(tween(180)) + shrinkVertically(tween(240)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    val width = pageWidthPx.value
                        .toFloat().coerceAtLeast(1f)
                    val progress =
                        (abs(pageOffset.value) / width)
                            .coerceIn(0f, 1f)
                    alpha = 1f - progress *
                        (showLyrics.compareTo(false) xor 1)
                },
        ) {
            StatusSlot(
                error = state.error,
                lyricFailed = state.lyricFailed,
                speed = state.speed,
                pitchSemitones = state.pitchSemitones,
                sleepAfterCurrent = state.sleepAfterCurrent,
                sleepRemainingMs = state.sleepRemainingMs,
                abLoopA = state.abLoopA,
                abLoopB = state.abLoopB,
                onIntent = onIntent,
                reservedHeight = layout.statusSlotHeightDp.dp,
            )
            ProgressSection(
                durationMs = state.durationMs,
                songKey = state.song?.let { "${it.source.name}|${it.id}" },
                hasMedia = state.hasMedia,
                positionState = positionState,
                waveformFlow = waveformFlow,
                onIntent = onIntent,
            )
            MainControlRow(
                song = state.song,
                hasMedia = state.hasMedia,
                hasNext = state.hasNext,
                hasPrevious = state.hasPrevious,
                isBuffering = state.isBuffering,
                isFavorite = state.isFavorite,
                playWhenReady = state.playWhenReady,
                onIntent = onIntent,
                onOpenQueue = onOpenQueue,
            )
            SecondaryControlRow(
                actualQuality = state.actualQuality,
                quality = state.quality,
                isQualitySwitching = state.isQualitySwitching,
                hasMedia = state.hasMedia,
                playMode = state.playMode,
                onQuality = { onIntent(PlayerIntent.ToggleTuning) },
                onVolume = onVolume,
                onAddToPlaylist = onAddToPlaylist,
                onDownload = {
                    onIntent(PlayerIntent.DownloadCurrent(song))
                },
                onCyclePlayMode = { onIntent(PlayerIntent.CyclePlayMode) },
                onMore = onMore,
            )
            Spacer(Modifier.height(PlayerLayoutSpec.BOTTOM_GAP_DP.dp))
        }
    }
}

/** 歌词模式底部控制：overlay 定位由调用处 modifier 决定，显隐不挤歌词 */
@Composable
internal fun CoverModeContent(
    layout: PlayerLayoutMetrics,
    song: Song?,
    isPlaying: Boolean,
    lyric: Lyric,
    positionState: androidx.compose.runtime.State<Long>,
    spectrumFlow: StateFlow<FloatArray>,
    spectrumStyle: SpectrumStyle,
    beatPulseFlow: StateFlow<Float>,
    beatPulseEnabled: Boolean,
    showSpectrum: Boolean,
    coverColor: Color,
    vinylDecor: Boolean,
    onIntent: (PlayerIntent) -> Unit,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
    onCoverTap: () -> Unit,
    onCoverDoubleTap: () -> Unit,
    onSpectrumTap: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYieYuTokens.current
    Column(modifier = modifier.fillMaxWidth()) {
        // 封面区即 weight 剩余区：黑胶顶对齐 + 分配的上间隙落锚点，
        // 直径按实际约束再钳一遍，任何屏高/字体下都是正圆
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.TopCenter,
        ) {
            val diameter = minOf(
                layout.coverDiameterDp.dp, maxWidth, maxHeight,
            )
            val topGap = minOf(
                layout.coverTopGapDp.dp,
                (maxHeight - diameter).coerceAtLeast(0.dp),
            )
            VinylCoverArt(
                song = song,
                // 旋转跟真实播放：解析/缓冲没出声时不转，不假装在播
                isPlaying = isPlaying,
                glow = coverColor,
                onTap = onCoverTap,
                onDoubleTap = onCoverDoubleTap,
                modifier = Modifier
                    .padding(top = topGap)
                    .size(diameter),
                vinylDecor = vinylDecor,
            )
        }
        Spacer(Modifier.height(layout.coverTitleGapDp.dp))
        Box(
            modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            MarqueeText(
                text = song?.title ?: "未在播放",
                style = MaterialTheme.typography.headlineSmall,
                color = tokens.onBackground,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Start,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(2.dp))
        Box(
            modifier = Modifier.fillMaxWidth().heightIn(min = 22.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            song?.let { playingSong ->
                // 歌手名/专辑名可点进详情页（没 id 靠名字降级搜）
                ArtistAlbumText(
                    song = playingSong,
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.onBackgroundVariant,
                    linkColor = tokens.onBackground,
                    onOpenArtist = onOpenArtist,
                    onOpenAlbum = onOpenAlbum,
                )
            } ?: run {
                Text(
                    text = "去搜索页挑一首歌",
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.onBackgroundVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        LyricWindowLeaf(
            lyric = lyric,
            artist = song?.artist.orEmpty(),
            positionState = positionState,
            onIntent = onIntent,
            height = layout.lyricWindowHeightDp.dp,
        )
        Box(
            modifier = Modifier.fillMaxWidth()
                .height(layout.spectrumHeightDp.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (showSpectrum) {
                SpectrumLeaf(
                    spectrumFlow, spectrumStyle,
                    barHeight = layout.spectrumHeightDp.dp,
                    beatPulseFlow = beatPulseFlow,
                    beatPulseEnabled = beatPulseEnabled,
                    onTap = onSpectrumTap,
                )
            }
        }
    }
}

/** 沉浸歌词叶子：读单一时钟，换行/逐字才重组对应行，整页不动 */
@Composable
internal fun StatusSlot(
    error: String?,
    lyricFailed: Boolean,
    speed: Float,
    pitchSemitones: Int,
    sleepAfterCurrent: Boolean,
    sleepRemainingMs: Long?,
    abLoopA: Long?,
    abLoopB: Long?,
    onIntent: (PlayerIntent) -> Unit,
    reservedHeight: Dp = 16.dp,
) {
    val tokens = LocalYieYuTokens.current
    Box(
        // 错误时允许长高：人话文案最长两行要看得全。平时预留高随屏高自适应（矮屏 0、
        // 高屏 16），空槽不再挤压封面；真有状态时槽体长高，只在那一刻移位。
        modifier = Modifier.fillMaxWidth()
            .heightIn(min = reservedHeight, max = 64.dp),
        contentAlignment = Alignment.Center,
    ) {
        // 播放错误优先于歌词失败：先让人能重试播放，歌词失败行等错误清掉再露
        playbackErrorHumanText(error)?.let { human ->
            TextButton(
                onClick = { onIntent(PlayerIntent.Retry) },
                modifier = Modifier.height(48.dp),
            ) {
                Text(
                    "$human · 点按重试",
                    color = tokens.onBackgroundVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                )
            }
        } ?: when {
            lyricFailed -> TextButton(
                onClick = { onIntent(PlayerIntent.RetryLyric) },
                modifier = Modifier.height(48.dp),
            ) {
                Text(
                    "歌词加载失败 · 点击重试",
                    color = tokens.onBackgroundVariant,
                )
            }
            else -> PlaybackFeatureStatus(speed, pitchSemitones, sleepAfterCurrent, sleepRemainingMs, abLoopA, abLoopB)
        }
    }
}

@Composable
internal fun SpectrumLeaf(
    spectrumFlow: StateFlow<FloatArray>,
    style: SpectrumStyle = SpectrumStyle.BARS,
    barHeight: Dp? = null,
    beatPulseFlow: StateFlow<Float> =
        kotlinx.coroutines.flow.MutableStateFlow(0f),
    beatPulseEnabled: Boolean = true,
    /** 点频谱进全屏流体可视化；null 不可点 */
    onTap: (() -> Unit)? = null,
) {
    val spectrum by spectrumFlow.collectAsStateWithLifecycle()
    // 节拍脉冲只在这个叶子收集（与频谱同 20fps），整页不跟着重组；
    // 开关关时传 0，画面与无脉冲时一致
    val beatPulse by beatPulseFlow.collectAsStateWithLifecycle()
    // 环形需要纵向空间才成环，其余样式保持原 48dp 不挤版式
    SpectrumView(
        bins = spectrum,
        style = style,
        modifier = onTap?.let { tap -> Modifier.clickable { tap() } }
            ?: Modifier,
        barHeight = barHeight
            ?: listOf(48.dp, 104.dp)
                [(style == SpectrumStyle.RING).compareTo(false)],
        beatPulse = beatPulse * beatPulseEnabled.compareTo(false),
    )
}

/** 倍速/变调/定时/A-B 状态行：有任一生效才显示 */
