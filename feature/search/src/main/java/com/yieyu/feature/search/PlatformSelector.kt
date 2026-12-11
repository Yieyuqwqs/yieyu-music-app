package com.yieyu.feature.search

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.repository.MusicPlatform

/**
 * 顶部平台行：左边是当前平台，右边是「更换」。
 * 两处都可点，展开后用 [PlatformMenu] 贴在它下面。
 *
 * [onCoordinates] 把本行的 LayoutCoordinates 交给调用方：
 * 下拉卡片的位置由调用方用 `box.localPositionOf(row, …)` 算，比钉死 dp 稳
 * （Compose 1.7 里没有 `positionInParent()`，别再用它）。
 */
@Composable
internal fun PlatformRow(
    current: MusicPlatform,
    expanded: Boolean,
    onToggle: () -> Unit,
    onCoordinates: (LayoutCoordinates) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords ->
                if (coords.isAttached) onCoordinates(coords)
            }
            .padding(start = 20.dp, end = 16.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = current.label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onToggle)
                .padding(vertical = 6.dp),
        )
        Text(
            text = if (expanded) "收起" else "更换",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
            modifier = Modifier
                .clickable(onClick = onToggle)
                .padding(horizontal = 4.dp, vertical = 6.dp),
        )
    }
}

/** 点空白处收起；顺手压暗一点背景，让白卡片更立起来 */
@Composable
internal fun PlatformScrim(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.10f))
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onDismiss,
            ),
    )
}

/**
 * 展开的平台列表：白底圆角卡片，当前项高亮，无分隔线。
 *
 * 每项下面标真实能力（[MusicPlatform.capabilityNote]）：
 * 可搜索·可播放 / 降级搜索·可播放 / 可搜索·暂不可播放 / 未接入。
 * 能搜的（含降级与可搜不可播）都可选；未接入的灰掉，点了给如实说明，
 * 避免用户选了之后搜不到还以为坏了。
 */
@Composable
internal fun PlatformMenu(
    current: MusicPlatform,
    onSelect: (MusicPlatform) -> Unit,
    onUnsupported: (MusicPlatform) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.widthIn(min = 176.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 0.dp,
        shadowElevation = 14.dp,
    ) {
        Column(Modifier.padding(vertical = 8.dp)) {
            MusicPlatform.entries.forEach { platform ->
                val selected = platform == current
                val searchable = platform.searchable
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            if (searchable) onSelect(platform) else onUnsupported(platform)
                        }
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                ) {
                    Text(
                        text = platform.label,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = when {
                            selected -> MaterialTheme.colorScheme.primary
                            searchable -> MaterialTheme.colorScheme.onSurface
                            else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        },
                    )
                    Text(
                        text = platform.capabilityNote,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                            alpha = if (searchable) 0.75f else 0.5f,
                        ),
                    )
                }
            }
        }
    }
}
