package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.abs
import kotlinx.coroutines.flow.collect

/** 分页单层：settled 页随手移出并轻微缩小淡出，另一页从其所在侧（封面在左、
 * 歌词在右）滑入恢复。位移只在 graphicsLayer 里读[pageOffset]/[pageWidthPx]，拖动逐帧不重组。 */
@Composable
internal fun PagerPageLayer(
    side: PagerSide,
    showLyrics: Boolean,
    pageOffset: androidx.compose.runtime.State<Float>,
    pageWidthPx: androidx.compose.runtime.State<Int>,
    content: @Composable ColumnScope.() -> Unit,
) {
    val isCurrentPage = (side == PagerSide.LYRICS) == showLyrics
    Column(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                val width = pageWidthPx.value.toFloat().coerceAtLeast(1f)
                val offset = pageOffset.value
                val progress = (abs(offset) / width).coerceIn(0f, 1f)
                // 当前页随进度淡出缩小、邻页反之，线性插值一式
                alpha = 0.75f + 0.25f * progress +
                    isCurrentPage.compareTo(false) *
                    (0.25f - 0.5f * progress)
                val scale = 0.97f + 0.03f * progress +
                    isCurrentPage.compareTo(false) *
                    (0.03f - 0.06f * progress)
                // 横移含接缝补偿（见 pagerLayerTranslationX），
                // 缩放后的相邻边重合、落位恰为 0，不露边
                translationX = pagerLayerTranslationX(
                    sideIndex = side.ordinal,
                    currentIndex = showLyrics.compareTo(false),
                    offset = offset,
                    widthPx = width,
                    scale = scale,
                )
                scaleX = scale
                scaleY = scale
            },
        content = content,
    )
}

