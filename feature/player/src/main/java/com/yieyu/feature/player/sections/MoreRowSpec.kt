package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.height
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.flow.collect

/**
 * 「更多」菜单行描述符（批 C 表驱动）：五区行清单声明式列出，id 序列守卫
 * 钉住入口与顺序；双态图标/文案/副标收口进 alt 字段（收藏、EQ 启用、
 * 无歌词提示），条件行进 visible。chevron 行点按仍是原地切区
 * （MoreSection ROOT↔子区 + 返回上一层），描述符只带标记与原 onClick，
 * 不改导航形态。bespoke 段（芯片流、各音效小节）走 Custom 逃生口。
 */
internal sealed interface MoreRowSpec {
    val id: String
    val visible: Boolean

    data class Menu(
        override val id: String,
        val icon: ImageVector,
        val label: String,
        val onClick: () -> Unit,
        val sublabel: String? = null,
        val altIcon: ImageVector? = null,
        val altLabel: String? = null,
        val altSublabel: String? = null,
        val useAlt: Boolean = false,
        val enabled: Boolean = true,
        val chevron: Boolean = false,
        override val visible: Boolean = true,
    ) : MoreRowSpec

    data class Switch(
        override val id: String,
        val label: String,
        val checked: Boolean,
        val onCheckedChange: (Boolean) -> Unit,
        val sublabel: String? = null,
        override val visible: Boolean = true,
    ) : MoreRowSpec

    data class Gap(
        override val id: String,
        val height: Dp,
        override val visible: Boolean = true,
    ) : MoreRowSpec

    data class Custom(
        override val id: String,
        override val visible: Boolean = true,
        val content: @Composable () -> Unit,
    ) : MoreRowSpec
}

