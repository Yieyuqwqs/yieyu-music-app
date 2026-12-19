package com.yieyu.music

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.util.RecorderAudio
import com.yieyu.core.domain.util.RecordingFormat
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.rememberRetainedLazyListState
import com.yieyu.core.ui.LocalYieYuTokens
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

/** 高清录音机页（资料库工具 > 高清录音）：格式选择 / 电平表 /录制暂停停止 / 录音列表播放分享删除。权
 * 限拒绝给系统设置引导。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HiResRecorderPage(
    viewModel: HiResRecorderViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current
    val context = LocalContext.current
    var micDenied by remember { mutableStateOf(false) }
    var deleteCandidate by remember { mutableStateOf<RecordingItem?>(null) }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        micDenied = !granted
        granted.takeIf { it }?.let { viewModel.startRecording() }
    }

    LaunchedEffect(state.message) {
        state.message?.let {
            delay(4_000L)
            viewModel.consumeMessage()
        }
    }
    LaunchedEffect(Unit) { viewModel.refreshList() }

    // 录制中保持屏幕常亮：息屏被系统杀进程会断录，如实防一手
    DisposableEffect(state.isRecording) {
        val window = (context as? Activity)?.window
        state.isRecording.takeIf { it }?.let {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    LazyColumn(
        state = rememberRetainedLazyListState("library:recorder"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            horizontal = 20.dp, vertical = 12.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item {
            Text(
                text = "48kHz / 16bit 无损采集。录音存 App 私有目录，" +
                    "删 App 一并删；重要录音请分享出去备份。" +
                    "开始录音会自动暂停音乐播放。",
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBackgroundVariant,
            )
        }
        item {
            Text(
                text = "格式",
                style = MaterialTheme.typography.labelMedium,
                color = tokens.onBackgroundVariant,
                modifier = Modifier.padding(top = 16.dp),
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RecordingFormat.entries.forEach { format ->
                    CapsuleChip(
                        selected = state.format == format,
                        onClick = { viewModel.setFormat(format) },
                        enabled = !state.isRecording,
                        label = { Text(format.label) },
                    )
                }
            }
            Text(
                text = state.format.note +
                    "（自研固定预测编码，逐样本无损，体积略大于专业编码器）"
                        .takeIf { state.format == RecordingFormat.FLAC }
                        .orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBackgroundVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }

        // ---- 电平表 + 计时 ----
        item {
            Spacer(Modifier.height(20.dp))
            Text(
                text = RecorderAudio.formatElapsed(state.elapsedMs) +
                    when {
                        state.isRecording && state.isPaused -> " · 已暂停"
                        state.isRecording ->
                            " · 录制中（${listOf("单声道", "立体声")[(state.channels == 2).asBit()]}）"
                        else -> ""
                    },
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(12.dp))
            LevelMeter(
                fraction = state.level.meterFraction,
                peakHeldDb = state.peakHeldDb,
                clipping = state.level.clipping,
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "-60dB",
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.onBackgroundVariant,
                )
                Text(
                    // 削波文案/颜色表：下标 = 削波中 asBit
                    text = listOf(
                        "峰值 ${"%.0f".format(state.peakHeldDb)}dB",
                        "接近削波，离麦克风远一点",
                    )[state.level.clipping.asBit()],
                    style = MaterialTheme.typography.labelSmall,
                    color = listOf(
                        tokens.onBackgroundVariant,
                        MaterialTheme.colorScheme.error,
                    )[state.level.clipping.asBit()],
                )
                Text(
                    text = "0dB",
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.onBackgroundVariant,
                )
            }
        }

        item {
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                state.isRecording.takeUnless { it }?.let {
                    Button(onClick = {
                        // 开始动作表：下标 = 有麦克风权限 asBit
                        listOf(
                            { micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                            { viewModel.startRecording() },
                        )[viewModel.hasMicPermission().asBit()]()
                    }) { Text("开始录音") }
                }
                state.isRecording.takeIf { it }?.let {
                    OutlinedButton(onClick = { viewModel.togglePause() }) {
                        Text(listOf("暂停", "继续")[state.isPaused.asBit()])
                    }
                    Button(onClick = { viewModel.stopRecording() }) {
                        Text("停止并保存")
                    }
                }
            }
            (micDenied && !viewModel.hasMicPermission())
                .takeIf { it }?.let {
                Text(
                    text = "麦克风权限被拒绝，录音用不了；其他功能不受影响。",
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onBackgroundVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                TextButton(onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null),
                            ),
                        )
                    }
                }) { Text("去系统设置授权") }
            }
            state.message?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.accent,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }

        // ---- 录音列表 ----
        item {
            Text(
                text = "我的录音（${state.recordings.size}）",
                style = MaterialTheme.typography.labelMedium,
                color = tokens.onBackgroundVariant,
                modifier = Modifier.padding(top = 24.dp, bottom = 4.dp),
            )
            state.recordings.isEmpty().takeIf { it }?.let {
                Text(
                    text = "还没有录音。录好的会出现在这里，可播放、分享、删除。",
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onBackgroundVariant,
                )
            }
        }
        items(state.recordings, key = { it.file.absolutePath }) { item ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
            ) {
                Text(
                    text = item.file.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = buildString {
                        append(item.format.label)
                        append(" · ")
                        append(
                            item.durationMs?.let {
                                RecorderAudio.formatElapsed(it)
                            } ?: "时长未知",
                        )
                        append(" · ")
                        append(formatBytes(item.sizeBytes))
                        append(" · ")
                        append(
                            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                                .format(Date(item.modifiedAtMs)),
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onBackgroundVariant,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(onClick = { viewModel.play(item) }) {
                        Text("播放")
                    }
                    TextButton(onClick = { shareRecording(context, item) }) {
                        Text("分享")
                    }
                    TextButton(onClick = { deleteCandidate = item }) {
                        Text("删除")
                    }
                }
            }
        }
    }

    deleteCandidate?.let { item ->
        AlertDialog(
            onDismissRequest = { deleteCandidate = null },
            title = { Text("删除录音") },
            text = { Text("确定删除「${item.file.name}」？删了恢复不了。") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(item)
                    deleteCandidate = null
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { deleteCandidate = null }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun LevelMeter(fraction: Float, peakHeldDb: Float, clipping: Boolean) {
    val tokens = LocalYieYuTokens.current
    val peakFraction = ((peakHeldDb - RecorderAudio.METER_FLOOR_DB) /
        -RecorderAudio.METER_FLOOR_DB).coerceIn(0f, 1f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(18.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(tokens.onBackgroundVariant.copy(alpha = 0.18f)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .height(18.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(
                    listOf(tokens.accent, MaterialTheme.colorScheme.error)[
                        clipping.asBit()
                    ],
                ),
        )
        // 峰值保持刻度
        (peakFraction > 0f).takeIf { it }?.let {
            Box(
                modifier = Modifier
                    .fillMaxWidth(peakFraction)
                    .height(18.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .height(18.dp)
                        .background(MaterialTheme.colorScheme.onSurface),
                )
            }
        }
    }
}

private fun shareRecording(context: android.content.Context, item: RecordingItem) {
    runCatching {
        val uri = FileProvider.getUriForFile(
            context,
            context.packageName + ".fileprovider",
            item.file,
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = item.format.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享录音"))
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 -> "%.1fMB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024L -> "%.0fKB".format(bytes / 1024.0)
    else -> "${bytes}B"
}
