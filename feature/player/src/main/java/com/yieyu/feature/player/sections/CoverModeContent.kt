package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SpectrumStyle
import com.yieyu.core.ui.ArtistAlbumText
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.MarqueeText
import com.yieyu.feature.player.PlayerIntent
import com.yieyu.feature.player.PlayerLayoutMetrics
import com.yieyu.feature.player.VinylCoverArt
import com.yieyu.feature.player.lyricWindowHeightDp

/** 封面模式主体：大圆黑胶 + 左对齐歌名/歌手 + 歌词窗 + 小频谱。 */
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
            showSpectrum.takeIf { it }?.let { _ ->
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

