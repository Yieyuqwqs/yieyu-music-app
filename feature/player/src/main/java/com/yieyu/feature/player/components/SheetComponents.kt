package com.yieyu.feature.player.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.CapsuleSwitch
import com.yieyu.core.ui.GlassSurface
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import com.yieyu.core.ui.goldenSheetHeight
import kotlinx.coroutines.flow.collect

@Composable
internal fun PlayerSheet(
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Color.Transparent,
        dragHandle = null,
    ) {
        GlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = YieYuShapes.sheet,
            backdrop = false,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    // 面板统一 0.618 软锚点高度，内容在面板内滚动
                    .goldenSheetHeight()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                content = content,
            )
        }
    }
}

/** 面板头：二级板块给返回上一层，一级给关闭 */
@Composable
internal fun SheetHeader(
    title: String,
    onBack: (() -> Unit)? = null,
    onClose: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        onBack?.let { back ->
            IconButton(onClick = back, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回上一层",
                    tint = tokens.onBackground,
                )
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = tokens.onBackground,
            modifier = Modifier
                .weight(1f)
                .padding(
                    start = listOf(0.dp, 4.dp)
                        [(onBack == null).compareTo(false)],
                ),
        )
        IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = "关闭",
                tint = tokens.onBackgroundVariant,
            )
        }
    }
}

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

/** 面板里的开关行 */
@Composable
internal fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    sublabel: String? = null,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PanelRowText(
            label = label,
            sublabel = sublabel,
            alpha = 1f,
            modifier = Modifier.weight(1f),
            maxLines = Int.MAX_VALUE,
        )
        CapsuleSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** 手动换源候选面板：展开才去其他平台搜同曲，候选带置信标注；没匹配到/搜索失败如实呈现。点选原地替换当前曲保队
 * 列保进度。 */
