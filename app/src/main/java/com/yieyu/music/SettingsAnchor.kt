package com.yieyu.music

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import kotlinx.coroutines.delay

/**
 * 搜索跳转目标：条目锚点 id + 页内二级落点（解析器详情通道名，
 * 无则 null）+ 序号（同条目连点两次也能重新滚动高亮）。
 */
data class SettingsAnchorTarget(
    val id: String,
    val route: String? = null,
    val tick: Int = 0,
)

/** 当前跳转目标，由设置页根部提供，锚点与详情页各自认领 */
val LocalSettingsAnchorTarget = compositionLocalOf<SettingsAnchorTarget?> { null }

/**
 * 设置条目落点：被搜索命中跳转时滚入视野（BringIntoView），
 * 玻璃高亮（玻璃底 + 强调色细描边）停留后淡出——不用粗体、
 * 不用实心白框，与全设置玻璃质感一致。高亮只改底色描边，
 * 不改布局尺寸，淡出不跳版。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SettingsAnchor(
    id: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    val target = LocalSettingsAnchorTarget.current
    val requester = remember { BringIntoViewRequester() }
    val highlight = remember { Animatable(0f) }
    LaunchedEffect(target?.tick) {
        if (target?.id == id) {
            requester.bringIntoView()
            highlight.snapTo(1f)
            delay(1_100)
            highlight.animateTo(0f, animationSpec = tween(durationMillis = 900))
        }
    }
    val alpha = highlight.value
    Box(
        modifier = modifier
            .fillMaxWidth()
            .bringIntoViewRequester(requester)
            .background(
                tokens.glassTint.copy(alpha = alpha * 0.45f),
                YieYuShapes.medium,
            )
            .border(
                width = 1.dp,
                color = tokens.accent.copy(alpha = alpha),
                shape = YieYuShapes.medium,
            ),
    ) { content() }
}

/** 可选锚点包装：anchorId 为 null 时原样渲染，共用行组件统一走这里 */
@Composable
internal fun Anchored(
    anchorId: String?,
    content: @Composable () -> Unit,
) {
    when (anchorId) {
        null -> content()
        else -> SettingsAnchor(anchorId) { content() }
    }
}
