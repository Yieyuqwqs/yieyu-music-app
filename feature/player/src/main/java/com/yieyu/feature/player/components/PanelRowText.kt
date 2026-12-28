package com.yieyu.feature.player.components

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.layout.layout
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.collect

/** 面板行文本：标题 + 可选副标（MenuRow/SwitchRow 共用一处，alpha 统一乘） */
@Composable
internal fun PanelRowText(
    label: String,
    sublabel: String?,
    alpha: Float,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
) {
    val tokens = LocalYieYuTokens.current
    Column(modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = tokens.onBackground.copy(alpha = alpha),
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
        sublabel?.let { sub ->
            Text(
                text = sub,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBackgroundVariant.copy(alpha = alpha),
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

