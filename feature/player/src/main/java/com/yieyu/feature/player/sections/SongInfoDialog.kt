package com.yieyu.feature.player.sections

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.formatDuration
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.components.InfoRow
import com.yieyu.feature.player.PlayerUiState

/** 歌曲信息：元信息 */
@Composable
internal fun SongInfoDialog(state: PlayerUiState, onDismiss: () -> Unit) {
    val song = state.song
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("歌曲信息") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                song?.let { currentSong ->
                    InfoRow("歌名", currentSong.title)
                    InfoRow("歌手", currentSong.artist.ifBlank { "未知歌手" })
                    InfoRow("专辑", currentSong.album?.takeIf { it.isNotBlank() } ?: "—")
                    InfoRow(
                        "平台",
                        currentSong.source.label + (
                            state.actualSource
                                ?.takeIf { it != song.source }
                                ?.let { " · 实际播放来源 ${it.label}（已换源）" }
                                ?: ""
                            ),
                    )
                    InfoRow(
                        "音质",
                        "请求 ${state.quality.label}" +
                            (state.actualQuality?.let { " · 实际 ${it.label}" } ?: ""),
                    )
                    InfoRow(
                        "响度",
                        state.loudnessMeasuredLufs?.let {
                            String.format(java.util.Locale.US, "%.1f LUFS", it) +
                                (state.truePeakDbtp?.let { tp ->
                                    String.format(
                                        java.util.Locale.US, " · 真峰值 %.1f dBTP", tp,
                                    )
                                } ?: "")
                        } ?: "未测出（播放几秒后更新）",
                    )
                    InfoRow(
                        "音质真伪",
                        state.losslessSummary ?: "未开始分析",
                    )
                    InfoRow(
                        "节拍",
                        state.tempoSummary ?: "未开始分析",
                    )
                    InfoRow(
                        "调性",
                        state.keySummary ?: "未开始分析",
                    )
                    InfoRow(
                        "当前和弦",
                        state.chordSummary
                            ?: "未识别（静音/前奏/和声不明显时如实未知）",
                    )
                    InfoRow(
                        "时长",
                        formatDuration(
                            state.durationMs.takeIf { it > 0L }
                                ?: currentSong.durationMs,
                        ),
                    )
                } ?: Text("未在播放")
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        },
    )
}

