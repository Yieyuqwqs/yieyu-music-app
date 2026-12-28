package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.layout.layout
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.PlayerIntent

/** 状态行固定高度槽：播放错误/歌词失败/播放工具状态三选一，出现与消失都不改变布局尺寸（不挤压封面、不抖）。 */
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

