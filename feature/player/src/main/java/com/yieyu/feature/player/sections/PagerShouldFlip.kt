package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.offset
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.collect

/** 松手是否翻页：位移过 [PAGER_FLIP_FRACTION] 宽，或朝翻页方向甩动（速度过线且位移过最小量，
 * 防原地抖动误翻）。位移已过阈值时以位移为准（与主流分页器一致），反向小位移甩动永不翻页。 */
internal fun pagerShouldFlip(
    offset: Float,
    velocityX: Float,
    widthPx: Float,
    showLyrics: Boolean,
    flingVelocityPx: Float,
    minFlingOffsetPx: Float,
): Boolean {
    // 朝翻页方向归一符号：歌词页右滑为正、封面页左滑为正
    val direction = listOf(-1f, 1f)[showLyrics.compareTo(false)]
    val directedOffset = offset * direction
    return widthPx.takeIf { it > 0f }?.let {
        directedOffset > it * PAGER_FLIP_FRACTION ||
            (velocityX * direction > flingVelocityPx &&
                directedOffset > minFlingOffsetPx)
    } ?: false
}

