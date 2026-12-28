package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.collect

/** 越界橡皮筋：有效区间内 1:1，超出部分只跟 0.35 手 */
internal fun pagerRubberOffset(raw: Float, min: Float, max: Float): Float = when {
    raw < min -> min + (raw - min) * 0.35f
    raw > max -> max + (raw - max) * 0.35f
    else -> raw
}

