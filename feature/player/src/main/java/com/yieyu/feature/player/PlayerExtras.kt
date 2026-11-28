package com.yieyu.feature.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.player.PlayMode

/** 播放页底部工具行：播放模式 / 队列 / 调音 */
@Composable
internal fun ExtraRow(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
    onOpenQueue: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { onIntent(PlayerIntent.CyclePlayMode) }) {
            Icon(
                imageVector = state.playMode.icon(),
                contentDescription = state.playMode.label,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onOpenQueue, enabled = state.song != null) {
            Icon(
                imageVector = Icons.Filled.QueueMusic,
                contentDescription = "播放队列",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = { onIntent(PlayerIntent.ToggleTuning) }) {
            Icon(
                imageVector = Icons.Filled.Tune,
                contentDescription = "音质与增益",
                tint = if (state.showTuning) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

/** 音质档位 + C 层增益面板 */
@Composable
internal fun TuningDialog(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
) {
    AlertDialog(
        onDismissRequest = { onIntent(PlayerIntent.ToggleTuning) },
        title = { Text("音质与增益") },
        text = {
            Column {
                Text(
                    text = "音质档位",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AudioQuality.entries.forEach { quality ->
                        FilterChip(
                            selected = state.quality == quality,
                            onClick = { onIntent(PlayerIntent.QualityChanged(quality)) },
                            label = { Text(quality.label) },
                        )
                    }
                }

                Text(
                    text = "主增益（C 层处理）：${(state.gain * 100).toInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 16.dp),
                )
                Slider(
                    value = state.gain,
                    onValueChange = { onIntent(PlayerIntent.GainChanged(it)) },
                    valueRange = 0.5f..2.0f,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onIntent(PlayerIntent.ToggleTuning) }) { Text("完成") }
        },
    )
}

/** 播放模式图标 */
fun PlayMode.icon(): ImageVector = when (this) {
    PlayMode.LIST_LOOP -> Icons.Filled.Repeat
    PlayMode.SINGLE_LOOP -> Icons.Filled.RepeatOne
    PlayMode.SHUFFLE -> Icons.Filled.Shuffle
}

/** 音质文案 */
val AudioQuality.label: String
    get() = when (this) {
        AudioQuality.STANDARD -> "标准"
        AudioQuality.HIGH -> "高"
        AudioQuality.LOSSLESS -> "无损"
    }
