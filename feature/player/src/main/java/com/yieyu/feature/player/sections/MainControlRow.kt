package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.Song
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.BufferingSpinner
import com.yieyu.feature.player.PlayerIntent

/** 主控制行：收藏 / 上一首 / 播放暂停（强调色大图标无底）/ 下一首 / 队列 */
@Composable
internal fun MainControlRow(
    song: Song?,
    hasMedia: Boolean,
    hasNext: Boolean,
    hasPrevious: Boolean,
    isBuffering: Boolean,
    isFavorite: Boolean,
    playWhenReady: Boolean,
    onIntent: (PlayerIntent) -> Unit,
    onOpenQueue: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onIntent(PlayerIntent.ToggleFavorite(song))
            },
            enabled = hasMedia,
            modifier = Modifier.size(56.dp),
        ) {
            Icon(
                imageVector = listOf(
                    Icons.Filled.FavoriteBorder, Icons.Filled.Favorite,
                )[isFavorite.compareTo(false)],
                contentDescription = listOf("收藏", "取消收藏")
                    [isFavorite.compareTo(false)],
                tint = when {
                    !hasMedia -> tokens.onBackground.copy(alpha = 0.35f)
                    isFavorite -> Color(0xFFFF6B8A)
                    else -> tokens.onBackground
                },
                modifier = Modifier.size(28.dp),
            )
        }
        IconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onIntent(PlayerIntent.Previous)
            },
            enabled = hasPrevious,
            modifier = Modifier.size(56.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.SkipPrevious,
                contentDescription = "上一首",
                tint = tokens.onBackground.copy(
                    alpha = listOf(0.35f, 1f)[hasPrevious.compareTo(false)],
                ),
                modifier = Modifier.size(36.dp),
            )
        }
        IconButton(
            onClick = { onIntent(PlayerIntent.TogglePlay) },
            enabled = hasMedia,
            modifier = Modifier.size(72.dp),
        ) {
            isBuffering.takeIf { it }?.let {
                // 缓冲中 spinner 占播放键（仍可点暂停）
                BufferingSpinner(color = tokens.accent, size = 36.dp)
            } ?: Icon(
                imageVector = listOf(
                    Icons.Filled.PlayArrow, Icons.Filled.Pause,
                )[playWhenReady.compareTo(false)],
                contentDescription = listOf("播放", "暂停")
                    [playWhenReady.compareTo(false)],
                tint = tokens.accent.copy(
                    alpha = listOf(0.35f, 1f)[hasMedia.compareTo(false)],
                ),
                modifier = Modifier.size(52.dp),
            )
        }
        IconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onIntent(PlayerIntent.Next)
            },
            enabled = hasNext,
            modifier = Modifier.size(56.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.SkipNext,
                contentDescription = "下一首",
                tint = tokens.onBackground.copy(
                    alpha = listOf(0.35f, 1f)[hasNext.compareTo(false)],
                ),
                modifier = Modifier.size(36.dp),
            )
        }
        IconButton(onClick = onOpenQueue, modifier = Modifier.size(56.dp)) {
            Icon(
                imageVector = Icons.Filled.QueueMusic,
                contentDescription = "播放队列",
                tint = tokens.onBackground,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

