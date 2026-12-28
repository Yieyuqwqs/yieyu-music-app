package com.yieyu.feature.player.components

import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.BufferingSpinner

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

