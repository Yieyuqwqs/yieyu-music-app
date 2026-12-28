package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.collect

/**
 * 浮层描述符（批 C 表驱动）：清单顺序即叠放顺序，各浮层 visible 独立求值、
 * 可叠放，不互斥（歌单 sheet 上叠新建对话框的用例靠这个）。id 由守卫测试
 * 钉住顺序，防浮层入口被误删。visible 用 Boolean 不用谓词，判定留在建表处。
 */
internal data class OverlaySpec(
    val id: String,
    val visible: Boolean,
    val content: @Composable () -> Unit,
)

