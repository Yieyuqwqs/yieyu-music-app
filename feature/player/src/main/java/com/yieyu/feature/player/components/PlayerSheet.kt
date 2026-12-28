package com.yieyu.feature.player.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.GlassSurface
import com.yieyu.core.ui.YieYuShapes
import com.yieyu.core.ui.goldenSheetHeight
import kotlinx.coroutines.flow.collect

/** 播放页底部面板外壳：玻璃面 + 可滚动内容（与 SongActionsSheet 同一视觉） */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerSheet(
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Color.Transparent,
        dragHandle = null,
    ) {
        GlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = YieYuShapes.sheet,
            backdrop = false,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    // 面板统一 0.618 软锚点高度，内容在面板内滚动
                    .goldenSheetHeight()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                content = content,
            )
        }
    }
}

