package com.yieyu.feature.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.repository.MusicPlatform

/** 内置平台选择：目前只有网易云接通，其余四家明确标注未接入 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun PlatformDialog(
    state: SearchUiState,
    onIntent: (SearchIntent) -> Unit,
) {
    AlertDialog(
        onDismissRequest = { onIntent(SearchIntent.DismissPlatformDialog) },
        title = { Text("选择音乐平台") },
        text = {
            Column {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MusicPlatform.entries.forEach { platform ->
                        FilterChip(
                            selected = state.platform == platform,
                            enabled = platform.available,
                            onClick = { onIntent(SearchIntent.PlatformChanged(platform)) },
                            label = {
                                Text(if (platform.available) platform.label else "${platform.label}（待接入）")
                            },
                        )
                    }
                }
                Text(
                    text = "网易云已内置直连（明文接口，无需自建服务，匿名通常为 128k）；QQ / 酷狗 / 酷我 / 咪咕 需要各自签名算法，未做之前不会假装可用。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onIntent(SearchIntent.ApplyPlatform) }) { Text("应用") }
        },
        dismissButton = {
            TextButton(onClick = { onIntent(SearchIntent.DismissPlatformDialog) }) { Text("取消") }
        },
    )
}
