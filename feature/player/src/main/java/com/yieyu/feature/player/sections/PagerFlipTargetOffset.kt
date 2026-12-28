package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.collect

/** 点按/返回请求去 [lyrics] 面时分页位移的目标值（相对当前 settled 面）：
 * 请求面就是当前面时目标为 0——这覆盖了「翻页动画进行中按返回」：settled 面还没变、位移已过半。 */
internal fun pagerFlipTargetOffset(
    lyrics: Boolean,
    showLyrics: Boolean,
    widthPx: Float,
): Float = when {
    lyrics == showLyrics -> 0f
    lyrics -> -widthPx
    else -> widthPx
}

