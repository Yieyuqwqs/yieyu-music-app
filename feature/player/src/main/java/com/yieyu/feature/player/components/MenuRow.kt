package com.yieyu.feature.player.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.collect

/** 面板菜单行：图标 + 标题 + 副标 + 可选右箭头，行高 ≥56dp */
@Composable
internal fun MenuRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    sublabel: String? = null,
    enabled: Boolean = true,
    chevron: Boolean = false,
) {
    val tokens = LocalYieYuTokens.current
    val alpha = listOf(0.35f, 1f)[enabled.compareTo(false)]
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tokens.onBackground.copy(alpha = alpha),
            modifier = Modifier.size(24.dp),
        )
        Spacer(Modifier.width(14.dp))
        PanelRowText(
            label = label,
            sublabel = sublabel,
            alpha = alpha,
            modifier = Modifier.weight(1f),
        )
        // 右箭头内容表：0 无 / 1 箭头（行高由左侧内容定，不占位不变）
        listOf<@Composable () -> Unit>(
            {},
            {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = tokens.onBackgroundVariant,
                )
            },
        )[chevron.compareTo(false)]()
    }
}

