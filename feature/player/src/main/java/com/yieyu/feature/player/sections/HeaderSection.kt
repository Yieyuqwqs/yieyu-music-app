package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.collect

@Composable
internal fun CoverTopBar(
    hasMedia: Boolean,
    isQualitySwitching: Boolean,
    isBuffering: Boolean,
    onBack: () -> Unit,
    onInfo: () -> Unit,
    onShare: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = Icons.Filled.KeyboardArrowDown,
                contentDescription = "收起播放页",
                tint = tokens.onBackground,
                modifier = Modifier.size(32.dp),
            )
        }
        Spacer(Modifier.weight(1f))
        StatusHint(isQualitySwitching, isBuffering)
        IconButton(onClick = onInfo, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = Icons.Filled.Info,
                contentDescription = "歌曲信息",
                tint = tokens.onBackground,
                modifier = Modifier.size(26.dp),
            )
        }
        IconButton(
            onClick = onShare,
            enabled = hasMedia,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Share,
                contentDescription = "分享",
                tint = tokens.onBackground.copy(
                    alpha = listOf(0.35f, 1f)[hasMedia.compareTo(false)],
                ),
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

/** 歌词模式顶栏：左下拉收起，中歌名歌手，右更多（控制区隐藏后歌名不消失） */
@Composable
internal fun LyricsTopBar(
    title: String,
    artist: String,
    isQualitySwitching: Boolean,
    isBuffering: Boolean,
    onBack: () -> Unit,
    onMore: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = Icons.Filled.KeyboardArrowDown,
                contentDescription = "收起播放页",
                tint = tokens.onBackground,
                modifier = Modifier.size(32.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = tokens.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = artist,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBackgroundVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        StatusHint(isQualitySwitching, isBuffering)
        IconButton(onClick = onMore, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = Icons.Filled.MoreHoriz,
                contentDescription = "更多",
                tint = tokens.onBackground,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

/** 缓冲/切音质时的小提示（平时不占视觉，截图里顶栏是干净的） */
@Composable
internal fun StatusHint(isQualitySwitching: Boolean, isBuffering: Boolean) {
    val tokens = LocalYieYuTokens.current
    val text = when {
        isQualitySwitching -> "切换音质中…"
        isBuffering -> "缓冲中…"
        else -> null
    } ?: return
    BufferingSpinner(color = tokens.onBackgroundVariant, size = 14.dp)
    Spacer(Modifier.width(6.dp))
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = tokens.onBackgroundVariant,
    )
    Spacer(Modifier.width(4.dp))
}

/** 封面模式主体：大圆黑胶 + 左对齐歌名/歌手 + 歌词窗 + 小频谱。 */
