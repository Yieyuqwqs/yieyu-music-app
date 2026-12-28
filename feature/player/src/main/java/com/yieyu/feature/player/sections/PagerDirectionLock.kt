package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlin.math.abs
import kotlinx.coroutines.flow.collect

/** 方向锁定判定：横纵共用同一锁定距离。旧实现横向 10dp 就锁、纵向要过 touchSlop（约 18dp）才让路，
 * 斜向滚歌词时横向分量先过线把手势抢成分页、歌词滚动被取消。 */
internal fun pagerDirectionLock(
    dx: Float,
    dy: Float,
    lockThresholdPx: Float,
): PagerDirection = when {
    abs(dy) > lockThresholdPx && abs(dy) >= abs(dx) -> PagerDirection.VERTICAL
    abs(dx) > lockThresholdPx && abs(dx) > abs(dy) * 1.15f -> PagerDirection.HORIZONTAL
    else -> PagerDirection.UNDECIDED
}

