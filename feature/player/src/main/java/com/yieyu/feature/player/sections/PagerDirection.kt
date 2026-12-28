package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.collect

/** 横滑分页手势的方向锁定结果 */
internal enum class PagerDirection { UNDECIDED, HORIZONTAL, VERTICAL }

