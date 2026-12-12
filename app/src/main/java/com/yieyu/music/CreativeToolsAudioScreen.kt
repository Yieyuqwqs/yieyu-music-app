package com.yieyu.music

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.util.AudioTagCodec
import com.yieyu.core.domain.util.AudioTags
import com.yieyu.core.domain.util.ClipPlanner
import com.yieyu.core.domain.util.TranscodePlanner
import com.yieyu.core.domain.util.TranscodeTarget
import com.yieyu.core.ui.CapsuleSegmented
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.rememberRetainedLazyListState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 铃声剪辑 / 标签编辑 / 转码三个子页。共用源文件选择与成品导出条
 * （见 CreativeToolsScreen），这里只管各自的小节与参数。
 */

// ---------------------------------------------------------------------------
// 铃声剪辑
// ---------------------------------------------------------------------------

@Composable
internal fun RingtonePage(
    viewModel: CreativeToolsViewModel,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    var source by remember { mutableStateOf<CreativeSourceFile?>(null) }
    val durationMs = source?.info?.durationMs ?: 0L

    // 起止以秒为单位拖动；换源时重置到「开头 30 秒」
    var startSec by remember(source?.uri) { mutableFloatStateOf(0f) }
    var endSec by remember(source?.uri, durationMs) {
        mutableFloatStateOf(
            if (durationMs > 0L) {
                minOf(30f, durationMs / 1000f)
            } else {
                30f
            },
        )
    }
    var fadeInSec by rememberSaveable { mutableFloatStateOf(0.5f) }
    var fadeOutSec by rememberSaveable { mutableFloatStateOf(1.5f) }

    val plan = remember(startSec, endSec, fadeInSec, fadeOutSec, durationMs) {
        ClipPlanner.plan(
            startMs = (startSec * 1000).toLong(),
            endMs = (endSec * 1000).toLong(),
            fadeInMs = (fadeInSec * 1000).toLong(),
            fadeOutMs = (fadeOutSec * 1000).toLong(),
            durationMs = durationMs,
        )
    }
    val busy = state.busyLabel != null

    LazyColumn(
        state = rememberRetainedLazyListState("creative:ringtone"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { CreativeSectionTitle("选源文件") }
        item {
            CreativeSourcePicker(viewModel, source) { source = it }
        }
        if (source != null) {
            item { CreativeSectionTitle("截取片段（3–60 秒）") }
            item {
                CreativeCard {
                    if (durationMs <= 0L) {
                        Text(
                            "源时长未知：片段终点按你选的位置截，" +
                                "超出文件尾的部分会自动结束。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    val maxSec = if (durationMs > 0L) {
                        durationMs / 1000f
                    } else {
                        600f
                    }
                    CreativeSliderRow(
                        label = "起点",
                        valueText = formatClock((startSec * 1000).toLong()),
                        value = startSec.coerceIn(0f, maxSec),
                        range = 0f..maxSec,
                        onChange = { startSec = it },
                    )
                    CreativeSliderRow(
                        label = "终点",
                        valueText = formatClock((endSec * 1000).toLong()),
                        value = endSec.coerceIn(0f, maxSec),
                        range = 0f..maxSec,
                        onChange = { endSec = it },
                    )
                    Text(
                        if (plan != null) {
                            "片段 ${formatClock(plan.durationMs)}" +
                                "（${formatClock(plan.startMs)} → ${formatClock(plan.endMs)}）"
                        } else {
                            "片段不成立：终点要晚于起点，且长度至少 " +
                                "${ClipPlanner.MIN_CLIP_MS / 1000} 秒"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (plan != null) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                }
            }
            item { CreativeSectionTitle("淡入淡出") }
            item {
                CreativeCard {
                    val maxFade = ClipPlanner.MAX_FADE_MS / 1000f
                    CreativeSliderRow(
                        label = "淡入",
                        valueText = String.format(
                            java.util.Locale.CHINA, "%.1f 秒", fadeInSec,
                        ),
                        value = fadeInSec,
                        range = 0f..maxFade,
                        onChange = { fadeInSec = it },
                    )
                    CreativeSliderRow(
                        label = "淡出",
                        valueText = String.format(
                            java.util.Locale.CHINA, "%.1f 秒", fadeOutSec,
                        ),
                        value = fadeOutSec,
                        range = 0f..maxFade,
                        onChange = { fadeOutSec = it },
                    )
                    Text(
                        "等功率曲线淡入淡出，铃声响起不突兀、结束不戛然而止。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item { CreativeSectionTitle("导出") }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            val src = source ?: return@Button
                            val clip = plan ?: return@Button
                            viewModel.processAudio(
                                source = src,
                                target = TranscodeTarget.M4A_AAC,
                                aacBitrateBps = 192_000,
                                clip = clip,
                                thenInstallRingtone = true,
                            )
                        },
                        enabled = plan != null && !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("剪辑并设为系统铃声") }
                    OutlinedButton(
                        onClick = {
                            val src = source ?: return@OutlinedButton
                            val clip = plan ?: return@OutlinedButton
                            viewModel.processAudio(
                                source = src,
                                target = TranscodeTarget.M4A_AAC,
                                aacBitrateBps = 192_000,
                                clip = clip,
                                thenInstallRingtone = false,
                            )
                        },
                        enabled = plan != null && !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("只导出铃声文件（M4A）") }
                    Text(
                        "设为系统铃声走系统铃声库（MediaStore + RingtoneManager）；" +
                            "改默认铃声需要「修改系统设置」权限，没授权时会引导你去开，" +
                            "剪好的铃声不会丢。输出为 AAC 192kbps。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        // 已入库待授权：给出去授权 + 重试的明确路径
        if (state.installedRingtoneUri != null) {
            item {
                CreativeCard {
                    Text(
                        "铃声已存入系统铃声库，还差一步设为默认",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_WRITE_SETTINGS,
                                            Uri.parse("package:${context.packageName}"),
                                        ),
                                    )
                                }.onFailure {
                                    onMessage("打不开系统授权页，请到系统设置里手动授权")
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("去授权") }
                        Button(
                            onClick = { viewModel.retrySetDefaultRingtone() },
                            modifier = Modifier.weight(1f),
                        ) { Text("已授权，设为默认") }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 标签 / 封面编辑
// ---------------------------------------------------------------------------

@Composable
internal fun TagEditPage(
    viewModel: CreativeToolsViewModel,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by viewModel.state.collectAsStateWithLifecycle()
    var source by remember { mutableStateOf<CreativeSourceFile?>(null) }
    var session by remember { mutableStateOf<TagSession?>(null) }
    var loading by remember { mutableStateOf(false) }

    var title by remember(session) { mutableStateOf(session?.inspection?.tags?.title ?: "") }
    var artist by remember(session) { mutableStateOf(session?.inspection?.tags?.artist ?: "") }
    var album by remember(session) { mutableStateOf(session?.inspection?.tags?.album ?: "") }
    var year by remember(session) { mutableStateOf(session?.inspection?.tags?.year ?: "") }
    var genre by remember(session) { mutableStateOf(session?.inspection?.tags?.genre ?: "") }
    var track by remember(session) { mutableStateOf(session?.inspection?.tags?.track ?: "") }
    var coverAction by remember(session) {
        mutableStateOf<AudioTagCodec.CoverAction>(AudioTagCodec.CoverAction.Keep)
    }
    var showWriteBackConfirm by rememberSaveable { mutableStateOf(false) }

    // 封面预览：新封面优先，其次原封面；解码放 IO 且限尺寸
    val coverPreview by androidx.compose.runtime.produceState<Bitmap?>(
        null, session, coverAction,
    ) {
        val bytes = when (val action = coverAction) {
            is AudioTagCodec.CoverAction.Replace -> action.bytes
            AudioTagCodec.CoverAction.Remove -> null
            AudioTagCodec.CoverAction.Keep -> session?.inspection?.coverBytes
        }
        value = bytes?.let {
            withContext(Dispatchers.IO) {
                CreativeImageRenderer.decodeCoverPreview(it)
            }
        }
    }

    val coverPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val buffer = ByteArray(AudioTagCodec.MAX_COVER_BYTES + 1)
                        var read = 0
                        while (read < buffer.size) {
                            val count = input.read(buffer, read, buffer.size - read)
                            if (count < 0) break
                            read += count
                        }
                        buffer.copyOf(read)
                    }
                }.getOrNull()
            }
            when {
                bytes == null -> onMessage("读不了这张图片")
                bytes.size > AudioTagCodec.MAX_COVER_BYTES ->
                    onMessage("封面图片超过 8MB，请换一张小一点的")
                AudioTagCodec.imageMimeOf(bytes) == null ->
                    onMessage("封面只支持 JPG / PNG 图片")
                else -> coverAction = AudioTagCodec.CoverAction.Replace(bytes)
            }
        }
    }

    fun editedTags() = AudioTags(
        title = title, artist = artist, album = album,
        year = year, genre = genre, track = track,
    )

    val busy = state.busyLabel != null
    val inspection = session?.inspection

    LazyColumn(
        state = rememberRetainedLazyListState("creative:tags"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { CreativeSectionTitle("选源文件（已下载或本地）") }
        item {
            CreativeSourcePicker(viewModel, source) { picked ->
                source = picked
                session = null
                loading = true
                scope.launch {
                    runCatching { viewModel.loadTagSession(picked) }
                        .onSuccess { session = it }
                        .onFailure {
                            onMessage(it.message ?: "读取标签失败")
                        }
                    loading = false
                }
            }
        }
        if (loading) {
            item { Text("正在读取标签…", style = MaterialTheme.typography.bodyMedium) }
        }
        if (inspection != null) {
            item {
                CreativeCard {
                    Text(
                        "格式：${inspection.format.label}",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                    )
                    if (!inspection.writable) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            inspection.unsupportedReason ?: "这个格式不支持写入标签",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "只改标签头，音频数据原样保留；歌词等未知标签帧也会保留。" +
                                "写回前会先生成完整副本并校验，校验不过不动原文件。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (inspection?.writable == true) {
            item { CreativeSectionTitle("标签") }
            item {
                CreativeCard {
                    TagField("标题", title) { title = it }
                    TagField("歌手", artist) { artist = it }
                    TagField("专辑", album) { album = it }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f)) {
                            TagField("年份", year) { year = it }
                        }
                        Column(Modifier.weight(1f)) {
                            TagField("音轨号", track) { track = it }
                        }
                    }
                    TagField("流派", genre) { genre = it }
                    editedTags().validate()?.let { error ->
                        Text(
                            error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
            item { CreativeSectionTitle("封面") }
            item {
                CreativeCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val preview = coverPreview
                        if (preview != null) {
                            Image(
                                bitmap = preview.asImageBitmap(),
                                contentDescription = "封面预览",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.size(88.dp)
                                    .clip(RoundedCornerShape(12.dp)),
                            )
                        } else {
                            Text(
                                "无封面",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(88.dp)
                                    .padding(top = 32.dp),
                            )
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    coverPicker.launch(arrayOf("image/jpeg", "image/png"))
                                },
                            ) { Text("换封面（JPG/PNG）") }
                            if (coverPreview != null ||
                                coverAction is AudioTagCodec.CoverAction.Replace
                            ) {
                                TextButton(
                                    onClick = {
                                        coverAction = AudioTagCodec.CoverAction.Remove
                                    },
                                ) { Text("移除封面") }
                            }
                            if (coverAction !is AudioTagCodec.CoverAction.Keep) {
                                TextButton(
                                    onClick = {
                                        coverAction = AudioTagCodec.CoverAction.Keep
                                    },
                                ) { Text("恢复原封面") }
                            }
                        }
                    }
                }
            }
            item { CreativeSectionTitle("保存") }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { showWriteBackConfirm = true },
                        enabled = !busy && editedTags().validate() == null,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("写回原文件") }
                    OutlinedButton(
                        onClick = {
                            session?.let {
                                viewModel.saveTags(
                                    it, editedTags(), coverAction, writeBack = false,
                                )
                            }
                        },
                        enabled = !busy && editedTags().validate() == null,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("导出编辑副本（原文件不动）") }
                    Text(
                        if (source?.fromDownloads == true) {
                            "已下载文件在下载目录里，写回走下载目录的写授权。"
                        } else {
                            "本地文件写回需要系统授予写权限；没授权时写回会如实失败，" +
                                "并保留编辑副本让你保存替换。"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    if (showWriteBackConfirm) {
        AlertDialog(
            onDismissRequest = { showWriteBackConfirm = false },
            title = { Text("写回原文件？") },
            text = {
                Text(
                    "将直接改写「${source?.displayName ?: ""}」的标签头。" +
                        "写入前会生成完整副本并校验；但写回过程若被系统中断，" +
                        "原文件可能损坏——重要文件建议先导出副本备份。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showWriteBackConfirm = false
                    session?.let {
                        viewModel.saveTags(
                            it, editedTags(), coverAction, writeBack = true,
                        )
                    }
                }) { Text("写回") }
            },
            dismissButton = {
                TextButton(onClick = { showWriteBackConfirm = false }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun TagField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    )
}

// ---------------------------------------------------------------------------
// 转码
// ---------------------------------------------------------------------------

@Composable
internal fun TranscodePage(
    viewModel: CreativeToolsViewModel,
    onMessage: (String) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var source by remember { mutableStateOf<CreativeSourceFile?>(null) }
    var targetIndex by rememberSaveable { mutableIntStateOf(0) }
    var bitrateIndex by rememberSaveable { mutableIntStateOf(1) }
    val target = TranscodeTarget.entries[targetIndex]
    val bitrate = TranscodePlanner.AAC_BITRATES[
        bitrateIndex.coerceIn(0, TranscodePlanner.AAC_BITRATES.lastIndex)
    ]
    val busy = state.busyLabel != null
    val info = source?.info
    val spec = if (info != null) {
        TranscodePlanner.outputSpec(target, info.sampleRate, info.channels)
    } else {
        null
    }
    val estimate = if (info != null && spec != null) {
        TranscodePlanner.estimateBytes(
            target, info.durationMs, bitrate, spec.sampleRate, spec.channels,
        )
    } else {
        null
    }

    LazyColumn(
        state = rememberRetainedLazyListState("creative:transcode"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { CreativeSectionTitle("选源文件") }
        item {
            CreativeSourcePicker(viewModel, source) { source = it }
        }
        item { CreativeSectionTitle("目标格式") }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CapsuleSegmented(
                    options = TranscodeTarget.entries.map { it.label },
                    selectedIndex = targetIndex,
                    onSelect = { targetIndex = it },
                )
                CreativeCard {
                    Text(
                        target.note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (spec != null) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            buildString {
                                append("输出 ${spec.sampleRate}Hz · ${spec.channels} 声道")
                                if (spec.resample) append("（源采样率将重采样）")
                                if (spec.droppedChannels) {
                                    append("（多声道只保留左右声道）")
                                }
                                estimate?.let {
                                    append(" · 预计约 ${formatBytesUi(it)}")
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (target == TranscodeTarget.M4A_AAC) {
                    Text(
                        "AAC 码率",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    CapsuleSegmented(
                        options = TranscodePlanner.AAC_BITRATES.map {
                            "${it / 1000}kbps"
                        },
                        selectedIndex = bitrateIndex,
                        onSelect = { bitrateIndex = it },
                    )
                }
            }
        }
        item { CreativeSectionTitle("能力边界（如实）") }
        item {
            CreativeCard {
                Text(
                    "· 输入：系统解码器能解的格式（MP3/FLAC/M4A/AAC/OGG/Opus/WAV 等）；" +
                        "APE、DSF、WMA 等解不了的会如实失败。\n" +
                        "· 输出只有 M4A(AAC) 与 WAV：Android 系统没有 MP3 编码器，" +
                        "不凑假格式。\n" +
                        "· 有损转有损会再损失一点音质；无损源转 M4A 是变小换通用，" +
                        "转 WAV 是保留解码信息但文件很大。\n" +
                        "· 标签不会自动带到新文件（转码只处理音频本身）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            Button(
                onClick = {
                    val src = source ?: return@Button
                    if (src.info == null) {
                        onMessage("这个文件读不出音频信息，转码大概率失败；换个文件试试")
                        return@Button
                    }
                    viewModel.processAudio(
                        source = src,
                        target = target,
                        aacBitrateBps = bitrate,
                        clip = null,
                        thenInstallRingtone = false,
                    )
                },
                enabled = source != null && !busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("开始转码") }
        }
    }
}

internal fun formatBytesUi(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> String.format(
        java.util.Locale.CHINA, "%.1f MB", bytes / 1024.0 / 1024.0,
    )
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

// ---------------------------------------------------------------------------
// 共用滑杆行（与外观设置页同款排版）
// ---------------------------------------------------------------------------

@Composable
internal fun CreativeSliderRow(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
) {
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = valueText,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        CapsuleSlider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
        )
    }
}
