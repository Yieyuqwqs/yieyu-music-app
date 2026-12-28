package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.components.StatusHint

/** 封面模式顶栏：左下拉收起，右信息 + 分享（对齐参考截图） */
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

