package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.collect

/** 横滑分页的两面：封面面在左、歌词面在右 */
internal enum class PagerSide { COVER, LYRICS }

