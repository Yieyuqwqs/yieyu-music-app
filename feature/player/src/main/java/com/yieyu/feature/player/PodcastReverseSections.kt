package com.yieyu.feature.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.MonoMode
import com.yieyu.core.domain.model.PodcastLogic
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.util.ReversePlaybackLogic
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch
import com.yieyu.core.ui.formatDuration
import java.util.Locale
import kotlinx.coroutines.flow.StateFlow

/**
 * 新功能批 D 线小板块：
 * - [ChannelSection]（更多 > 音效）：左右平衡 + 单耳混音；
 * - [PodcastSection]（更多 > 播放）：播客/有声书模式、书签、章节；
 * - [ReverseSection]（更多 > 播放）：整首倒放。
 * 每个小板块只放自己的控件，限制条件如实写在说明里，不摆假开关。
 */

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChannelSection(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
) {
    val labelStyle = MaterialTheme.typography.labelMedium
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val hintStyle = MaterialTheme.typography.bodySmall
    Column {
        Text(
            text = "左右平衡：" + when {
                state.channelBalance < -0.01f ->
                    "左 ${(-state.channelBalance * 100).toInt()}%"
                state.channelBalance > 0.01f ->
                    "右 ${(state.channelBalance * 100).toInt()}%"
                else -> "居中"
            },
            style = labelStyle, color = labelColor,
            modifier = Modifier.padding(top = 16.dp),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("左", style = hintStyle, color = labelColor)
            Spacer(Modifier.width(8.dp))
            CapsuleSlider(
                value = state.channelBalance,
                onValueChange = { value ->
                    // 靠近中心吸附居中，免得想回正却总差一点
                    val snapped = if (kotlin.math.abs(value) < 0.04f) 0f else value
                    onIntent(
                        PlayerIntent.ChannelBalanceChanged(snapped, state.monoMode),
                    )
                },
                valueRange = -1f..1f,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Text("右", style = hintStyle, color = labelColor)
        }
        Text(
            text = "只衰减对侧、不放大本侧：居中时逐样本原样，推满一侧另一侧静音。" +
                "播放链实时生效，拖动即听。",
            style = hintStyle, color = labelColor,
        )

        Text(
            text = "单耳混音",
            style = labelStyle, color = labelColor,
            modifier = Modifier.padding(top = 16.dp),
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MonoMode.entries.forEach { mode ->
                CapsuleChip(
                    selected = state.monoMode == mode,
                    onClick = {
                        onIntent(
                            PlayerIntent.ChannelBalanceChanged(
                                state.channelBalance, mode,
                            ),
                        )
                    },
                    label = { Text(mode.label) },
                )
            }
        }
        Text(
            text = "双声道下混成单声道再送到目标耳，另一侧静音——" +
                "只戴一只耳机也不丢另一声道的乐器。先平衡后下混，两者可叠加。",
            style = hintStyle, color = labelColor,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PodcastSection(
    state: PlayerUiState,
    positionFlow: StateFlow<Long>,
    onIntent: (PlayerIntent) -> Unit,
) {
    val labelStyle = MaterialTheme.typography.labelMedium
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val hintStyle = MaterialTheme.typography.bodySmall
    val positionMs by positionFlow.collectAsStateWithLifecycle()
    val isLocal = state.song?.isLocalFile() == true
    var chapterDialogOpen by remember { mutableStateOf(false) }

    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("播客 / 有声书模式", style = labelStyle, color = labelColor)
            Spacer(Modifier.width(8.dp))
            CapsuleSwitch(
                checked = state.podcastMode,
                onCheckedChange = { enabled ->
                    onIntent(
                        PlayerIntent.PodcastModeChanged(
                            enabled, state.podcastSkipSilence,
                        ),
                    )
                },
            )
        }
        Text(
            text = "本地文件与已下载内容：记住每集听到哪，下次接着听；" +
                "可加书签与章节。在线流不记进度（直链会过期）。" +
                "资料库「播客 / 有声书」里有继续听列表。",
            style = hintStyle, color = labelColor,
            modifier = Modifier.padding(top = 4.dp),
        )
        if (!state.podcastMode) return@Column

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("跳过静音", style = labelStyle, color = labelColor)
            Spacer(Modifier.width(8.dp))
            CapsuleSwitch(
                checked = state.podcastSkipSilence,
                onCheckedChange = { skip ->
                    onIntent(PlayerIntent.PodcastModeChanged(true, skip))
                },
            )
        }
        Text(
            text = "停顿、换气等长静音段自动跳过，进度与章节位置保持对齐。",
            style = hintStyle, color = labelColor,
            modifier = Modifier.padding(top = 4.dp),
        )

        Text(
            text = "倍速（保清晰）：" +
                String.format(Locale.US, "%.2fx", state.speed) +
                if (state.hqStretch) " · 高质量变速开" else " · 高质量变速关",
            style = labelStyle, color = labelColor,
            modifier = Modifier.padding(top = 16.dp),
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f).forEach { speed ->
                CapsuleChip(
                    selected = kotlin.math.abs(state.speed - speed) < 0.01f,
                    onClick = { onIntent(PlayerIntent.SpeedChanged(speed)) },
                    label = { Text(String.format(Locale.US, "%.2fx", speed)) },
                )
            }
        }
        Text(
            text = "开播客模式时已自动打开高质量变速（相位声码器，人声倍速不颤）；" +
                "想关在上方「高质量变速/变调」里关。",
            style = hintStyle, color = labelColor,
            modifier = Modifier.padding(top = 4.dp),
        )

        if (!isLocal) {
            Text(
                text = "当前是在线流：跳过静音与倍速可用，进度记忆/书签/章节" +
                    "要本地文件或先下载这集才有。",
                style = hintStyle,
                color = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.padding(top = 12.dp),
            )
            return@Column
        }

        // ---- 章节 ----
        Text(
            text = "章节" + if (state.podcastChapters.isEmpty()) {
                "（暂无）"
            } else {
                "（${state.podcastChapters.size} 章）"
            },
            style = labelStyle, color = labelColor,
            modifier = Modifier.padding(top = 16.dp),
        )
        if (state.podcastChapters.isEmpty()) {
            Text(
                text = "这个文件没有内嵌章节（MP3 的 ID3 章节会自动读出）。" +
                    "可以在当前进度手动加章节，下次打开还在。",
                style = hintStyle, color = labelColor,
                modifier = Modifier.padding(top = 4.dp),
            )
        } else {
            val currentIndex = PodcastLogic.chapterIndexAt(
                state.podcastChapters, positionMs,
            )
            state.podcastChapters.forEachIndexed { index, chapter ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onIntent(PlayerIntent.PodcastChapterJump(chapter.startMs))
                        }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = formatDuration(chapter.startMs),
                        style = hintStyle,
                        color = if (index == currentIndex) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            labelColor
                        },
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = chapter.title +
                            if (chapter.embedded) "" else "（手动）",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (index == currentIndex) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.weight(1f),
                    )
                    if (!chapter.embedded) {
                        TextButton(
                            onClick = {
                                onIntent(
                                    PlayerIntent.PodcastChapterRemove(chapter.startMs),
                                )
                            },
                        ) { Text("删") }
                    }
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CapsuleChip(
                    selected = false,
                    onClick = { onIntent(PlayerIntent.PodcastChapterPrevious) },
                    label = { Text("上一章") },
                )
                CapsuleChip(
                    selected = false,
                    onClick = { onIntent(PlayerIntent.PodcastChapterNext) },
                    enabled = PodcastLogic.nextChapterTargetMs(
                        state.podcastChapters, positionMs,
                    ) != null,
                    label = { Text("下一章") },
                )
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CapsuleChip(
                selected = false,
                onClick = { chapterDialogOpen = true },
                label = { Text("在当前进度加章节") },
            )
        }

        // ---- 书签 ----
        Text(
            text = "书签" + if (state.podcastBookmarks.isEmpty()) {
                "（暂无）"
            } else {
                "（${state.podcastBookmarks.size} 个）"
            },
            style = labelStyle, color = labelColor,
            modifier = Modifier.padding(top = 16.dp),
        )
        state.podcastBookmarks.forEach { bookmark ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        onIntent(
                            PlayerIntent.PodcastBookmarkJump(bookmark.positionMs),
                        )
                    }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = formatDuration(bookmark.positionMs),
                    style = hintStyle, color = labelColor,
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = bookmark.note.ifBlank { "书签" },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        onIntent(
                            PlayerIntent.PodcastBookmarkRemove(bookmark.positionMs),
                        )
                    },
                ) { Text("删") }
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CapsuleChip(
                selected = false,
                onClick = { onIntent(PlayerIntent.PodcastBookmarkAdd) },
                label = { Text("在当前进度加书签") },
            )
        }
    }

    if (chapterDialogOpen) {
        var title by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { chapterDialogOpen = false },
            title = { Text("加章节") },
            text = {
                Column {
                    Text(
                        text = "章节起点：" + formatDuration(positionMs),
                        style = hintStyle, color = labelColor,
                    )
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text("章节标题") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onIntent(
                            PlayerIntent.PodcastChapterAdd(
                                title.ifBlank { "章节" },
                            ),
                        )
                        chapterDialogOpen = false
                    },
                ) { Text("加上") }
            },
            dismissButton = {
                TextButton(onClick = { chapterDialogOpen = false }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
internal fun ReverseSection(
    state: PlayerUiState,
    positionFlow: StateFlow<Long>,
    onIntent: (PlayerIntent) -> Unit,
) {
    val labelStyle = MaterialTheme.typography.labelMedium
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val hintStyle = MaterialTheme.typography.bodySmall
    val positionMs by positionFlow.collectAsStateWithLifecycle()
    val rendering = state.reverseRendering
    val inReverse = state.reverseOriginal != null
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("倒放", style = labelStyle, color = labelColor)
            Spacer(Modifier.width(8.dp))
            CapsuleSwitch(
                checked = inReverse,
                onCheckedChange = { onIntent(PlayerIntent.ReverseToggle) },
                enabled = rendering == null && state.song != null,
            )
            if (rendering != null) {
                Spacer(Modifier.width(12.dp))
                Text(
                    text = "渲染倒放版 ${(rendering * 100).toInt()}%…",
                    style = hintStyle, color = labelColor,
                )
            }
        }
        Text(
            text = when {
                inReverse && state.durationMs > 0L ->
                    "倒放中：进度条走倒放时间线，当前对应原曲 " +
                        formatDuration(
                            ReversePlaybackLogic.toOriginalPositionMs(
                                positionMs, state.durationMs,
                            ),
                        ) + " 处；关掉回到原曲同一位置。"
                state.song?.isLocalFile() == true ->
                    "整首翻转后播放（本地文件）：开播前先渲染几秒并缓存，" +
                        "之后秒开。输出 16bit WAV，多声道只取左右。"
                else ->
                    "整首翻转后播放：本地文件与已下载内容可直接倒放；" +
                        "在线流不能边播边倒，先下载这首歌再开。"
            },
            style = hintStyle, color = labelColor,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}
