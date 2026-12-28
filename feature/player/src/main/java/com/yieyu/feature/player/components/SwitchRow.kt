package com.yieyu.feature.player.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.CapsuleSwitch
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.collect

/** 面板里的开关行 */
@Composable
internal fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    sublabel: String? = null,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PanelRowText(
            label = label,
            sublabel = sublabel,
            alpha = 1f,
            modifier = Modifier.weight(1f),
            maxLines = Int.MAX_VALUE,
        )
        CapsuleSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

