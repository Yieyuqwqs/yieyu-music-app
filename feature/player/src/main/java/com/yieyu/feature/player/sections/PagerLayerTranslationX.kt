package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.offset
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.collect

/** 单层横移量：名义位置（当前页为 [offset]、邻页再错开一整页宽）朝接缝补偿缩放内缩 (1-[scale
 * ])*宽/2——封面面（index 0）朝右、歌词面（index 1）朝左，符号即 (1-2*index)。 */
internal fun pagerLayerTranslationX(
    sideIndex: Int,
    currentIndex: Int,
    offset: Float,
    widthPx: Float,
    scale: Float,
): Float = offset + (sideIndex - currentIndex) * widthPx +
    (1 - 2 * sideIndex) * (1f - scale) * widthPx / 2f

