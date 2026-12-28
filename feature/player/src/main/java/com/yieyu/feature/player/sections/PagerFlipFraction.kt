package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.collect

// ---------- 封面↔歌词横滑分页判定（纯逻辑，单测钉住） ----------

/** 松手翻页位移阈值（占内容宽比例）；甩动可提前翻页 */
internal const val PAGER_FLIP_FRACTION = 0.28f

