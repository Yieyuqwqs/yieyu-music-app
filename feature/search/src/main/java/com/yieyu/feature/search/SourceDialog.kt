package com.yieyu.feature.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.repository.MusicSource

/** 音乐来源切换：内置示例 / NeteaseCloudMusicApi 兼容服务 */
@Composable
internal fun SourceDialog(
    state: SearchUiState,
    onIntent: (SearchIntent) -> Unit,
) {
    AlertDialog(
        onDismissRequest = { onIntent(SearchIntent.DismissSourceDialog) },
        title = { Text("音乐来源") },
        text = {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = state.source == MusicSource.MOCK,
                        onClick = { onIntent(SearchIntent.SourceChanged(MusicSource.MOCK)) },
                        label = { Text("内置示例") },
                    )
                    FilterChip(
                        selected = state.source == MusicSource.NETEASE,
                        onClick = { onIntent(SearchIntent.SourceChanged(MusicSource.NETEASE)) },
                        label = { Text("真实平台") },
                    )
                }

                if (state.source == MusicSource.NETEASE) {
                    Text(
                        text = "填 NeteaseCloudMusicApi 兼容服务地址（自建或公开实例），接口用到 search / song/url / lyric",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    OutlinedTextField(
                        value = state.sourceBaseUrl,
                        onValueChange = { onIntent(SearchIntent.BaseUrlChanged(it)) },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        singleLine = true,
                        placeholder = { Text("https://your-api.example.com/") },
                    )
                } else {
                    Text(
                        text = "当前为内置 12 首示例歌，开箱即用，不联网到任何音乐平台。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onIntent(SearchIntent.ApplySource) }) { Text("应用") }
        },
        dismissButton = {
            TextButton(onClick = { onIntent(SearchIntent.DismissSourceDialog) }) { Text("取消") }
        },
    )
}
