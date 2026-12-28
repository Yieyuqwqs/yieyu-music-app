package com.yieyu.feature.player.sections

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.Song
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.formatDuration
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.components.MenuRow
import com.yieyu.feature.player.components.PlayerSheet
import com.yieyu.feature.player.components.SheetHeader

@Composable
internal fun CrossSourceSheet(
    song: Song,
    actualSource: com.yieyu.core.domain.repository.MusicPlatform?,
    onLoad: suspend () -> List<com.yieyu.core.domain.util.CrossSourceCandidate>,
    onPick: (com.yieyu.core.domain.util.CrossSourceCandidate) -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    var result by remember(song.source, song.id) {
        mutableStateOf<Result<List<com.yieyu.core.domain.util.CrossSourceCandidate>>?>(null)
    }
    var retry by remember(song.source, song.id) { mutableStateOf(0) }
    LaunchedEffect(retry) {
        result.takeIf { it == null }?.let {
            result = try {
                Result.success(onLoad())
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
    PlayerSheet(onDismiss = onDismiss) {
        SheetHeader(title = "换源", onClose = onDismiss)
        Text(
            text = "「${song.title}」原平台 ${song.source.label}" +
                (actualSource?.takeIf { it != song.source }
                    ?.let { "，当前实际来源 ${it.label}" } ?: "") +
                "。点选后以该平台版本继续播，进度保留。",
            style = MaterialTheme.typography.bodySmall,
            color = tokens.onBackgroundVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
        val current = result
        when {
            current == null -> Text(
                text = "正在其他平台找同名同歌手的版本…",
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.onBackgroundVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
            )
            current.isFailure -> {
                Text(
                    text = "换源查找失败：${current.exceptionOrNull()?.message ?: "网络错误"}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.onBackgroundVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                )
                MenuRow(
                    icon = Icons.Filled.SwapHoriz,
                    label = "重试",
                    onClick = {
                        result = null
                        retry++
                    },
                )
            }
            current.getOrThrow().isEmpty() -> Text(
                text = "其他平台没匹配到同名同歌手、时长接近的版本。" +
                    "同名异曲和 Live/Remix 等不同版本不会列进来，免得换错歌。",
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.onBackgroundVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
            )
            else -> current.getOrThrow().forEach { candidate ->
                MenuRow(
                    icon = Icons.Filled.MusicNote,
                    label = candidate.song.source.label,
                    sublabel = "${candidate.song.title} — " +
                        candidate.song.artist.ifBlank { "未知歌手" } +
                        " · ${candidate.assessment.label}",
                    onClick = { onPick(candidate) },
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

/** 「更多」分层面板：第一层只列 播放/音效/歌曲/显示 四个板块 + 两个直达项，点板块进小板块（返回箭头回第一层），
 * 每层项数克制，不再一页堆全部。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VolumeDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    val maxVolume = remember(audioManager) {
        audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            .coerceAtLeast(1)
    }
    var volume by remember(audioManager) {
        mutableStateOf(
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat(),
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("音量") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = listOf(
                            Icons.Filled.VolumeUp, Icons.Filled.VolumeOff,
                        )[(volume <= 0f).compareTo(false)],
                        contentDescription = null,
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "${(volume / maxVolume * 100).roundToInt()}%",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                CapsuleSlider(
                    value = volume,
                    onValueChange = { value ->
                        volume = value
                        audioManager.setStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            value.roundToInt().coerceIn(0, maxVolume),
                            0,
                        )
                    },
                    valueRange = 0f..maxVolume.toFloat(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        },
    )
}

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

@Composable
internal fun InfoRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(72.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
    }
}

/** 分享：纯文本「歌名 - 歌手（平台）」走系统分享面板 */
internal fun shareSong(context: Context, song: Song) {
    val text = "${song.title} - ${song.artist}（${song.source.label}）"
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
        putExtra(Intent.EXTRA_SUBJECT, song.title)
    }
    runCatching {
        context.startActivity(Intent.createChooser(intent, "分享歌曲"))
    }
}
