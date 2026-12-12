package com.yieyu.music

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.repository.AudioEffectOptions
import com.yieyu.core.domain.util.IrLibrary
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「房间与空间音效」子页：大板块下两个小板块——
 * 房间声学修正（扫频测量/档案/开关强度）与音乐厅卷积 IR 库
 * （合成场馆/导入管理/试听切换）。动态范围扩展在播放页调音
 * 面板（紧跟多段压缩），这里只指路不重复放一套控件。
 *
 * 能力边界如实标注：手机麦克风未校准（近似修正）、合成 IR
 * 模型生成非实测、导入 IR 的格式/时长上限。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RoomIrPage(
    viewModel: RoomIrViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var permissionDenied by remember { mutableStateOf(false) }
    var profileName by remember { mutableStateOf("") }
    var deleteCandidate by remember {
        mutableStateOf<RoomIrViewModel.RoomProfile?>(null)
    }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            permissionDenied = false
            viewModel.startMeasurement()
        } else {
            permissionDenied = true
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val (name, bytes) = withContext(Dispatchers.IO) {
                readImportFile(context, uri)
            }
            if (bytes == null) {
                // 读不到/超限在 VM 侧没有入口，这里直接提示
                viewModel.importIr(name, ByteArray(0))
            } else {
                viewModel.importIr(name, bytes)
            }
        }
    }

    LaunchedEffect(Unit) { viewModel.refresh() }

    // ---------------------------------------------------------- 房间声学修正
    SettingsSectionTitle("房间声学修正（扫频测量）")
    SettingsNote(
        "用扬声器播放约 7 秒对数扫频、手机麦克风录制，反卷积估计" +
            "房间+扬声器频响，生成 31 段校正曲线挂在效果链尾" +
            "（与你的 31 段 EQ 分开，互不覆盖）。校正限幅：提升最多 " +
            "+6dB、衰减最多 -12dB，防过度增益爆音。",
    )
    SettingsNote(
        "如实说明：手机麦克风未经校准，扬声器与手机位置都会影响结果，" +
            "这是近似修正、不是专业测量。测的时候把手机放在平时听音" +
            "的位置，环境尽量安静，音量开到平时听歌的水平（太小测不准、" +
            "太大削波会直接判定无效）。录音只在本机内存分析，不上传。",
    )

    SettingsToggleRow(
        title = "房间校正",
        hint = when {
            state.roomEqProfileName != null ->
                "当前档案「${state.roomEqProfileName}」；关掉即撤销校正"
            state.roomEqEnabled -> "已开启；关掉即撤销校正"
            else -> "还没有应用的校正曲线，先测量或选一个档案"
        },
        checked = state.roomEqEnabled,
        onChange = viewModel::setRoomEqEnabled,
    )
    // 强度滑块恒显：还没档案/没开启时置灰
    Text(
        text = "校正强度 ${(state.roomEqStrength * 100).toInt()}%",
        style = MaterialTheme.typography.bodyMedium,
        color = LocalYieYuTokens.current.onBackground,
    )
    CapsuleSlider(
        value = state.roomEqStrength,
        onValueChange = { viewModel.setRoomEqStrength(it, commit = false) },
        onValueChangeFinished = {
            viewModel.setRoomEqStrength(state.roomEqStrength, commit = true)
        },
        valueRange = 0f..1f,
        enabled = state.roomEqEnabled || state.roomEqProfileName != null,
    )

    if (state.measuring) {
        SettingsInfoRow(
            "测量中",
            "${(state.measureProgress * 100).toInt()}%（请保持安静）",
        )
        CapsuleSlider(
            value = state.measureProgress,
            onValueChange = {},
            enabled = false,
            valueRange = 0f..1f,
        )
        OutlinedButton(onClick = viewModel::cancelMeasurement) {
            Text("取消测量")
        }
    } else {
        Button(
            onClick = {
                if (viewModel.hasMicPermission()) {
                    viewModel.startMeasurement()
                } else {
                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
        ) {
            Text("开始扫频测量（约 7 秒）")
        }
    }
    if (permissionDenied) {
        SettingsNote(
            "麦克风权限被拒绝：没有它就录不到扫频，测不了房间。" +
                "可以在系统设置里给本应用打开麦克风权限后重试；" +
                "权限只用于测量这几秒，录音不落盘不上传。",
        )
        OutlinedButton(
            onClick = {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null),
                )
                runCatching { context.startActivity(intent) }
            },
        ) {
            Text("去系统设置打开麦克风权限")
        }
    }

    val pending = state.pendingCorrection
    val metrics = state.pendingMetrics
    if (pending != null && metrics != null) {
        SettingsSectionTitle("测量结果（待确认）")
        SettingsInfoRow(
            "信噪比 / 峰值",
            String.format(
                Locale.US, "%.0f dB / %.0f dBFS",
                metrics.snrDb, metrics.peakDb,
            ),
        )
        SettingsInfoRow(
            "校正范围",
            String.format(
                Locale.US, "最大提升 %+.1f dB · 最大衰减 %+.1f dB",
                pending.max(), pending.min(),
            ),
        )
        SettingsNote(
            "曲线已平滑并限幅（+6/-12dB），20Hz 以下与 16kHz 以上" +
                "权重主动衰减（手机扬声器/麦克风在那两端不可靠）。" +
                "保存为档案后立即应用，强度可用上方推子缩放。",
        )
        OutlinedTextField(
            value = profileName,
            onValueChange = { profileName = it },
            label = { Text("房间档案名（如：客厅沙发位）") },
            singleLine = true,
            shape = YieYuShapes.card,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    viewModel.savePendingAsProfile(profileName)
                    profileName = ""
                },
            ) {
                Text("保存并应用")
            }
            OutlinedButton(onClick = viewModel::discardPending) {
                Text("丢弃这次结果")
            }
        }
    }

    if (state.profiles.isNotEmpty()) {
        SettingsSectionTitle("房间档案（最多 ${RoomIrViewModel.MAX_PROFILES} 个）")
        state.profiles.forEach { profile ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = profile.name +
                            if (profile.name == state.roomEqProfileName &&
                                state.roomEqEnabled
                            ) {
                                "（应用中）"
                            } else {
                                ""
                            },
                        style = MaterialTheme.typography.bodyMedium,
                        color = LocalYieYuTokens.current.onBackground,
                    )
                    Text(
                        text = String.format(
                            Locale.US, "校正 %+.1f .. %+.1f dB",
                            profile.correctionDb.min(),
                            profile.correctionDb.max(),
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = LocalYieYuTokens.current.onBackgroundVariant,
                    )
                }
                TextButton(onClick = { viewModel.applyProfile(profile) }) {
                    Text("应用")
                }
                TextButton(onClick = { deleteCandidate = profile }) {
                    Text("删除")
                }
            }
        }
    }

    // ---------------------------------------------------------- 音乐厅 IR 库
    Spacer(Modifier.height(8.dp))
    SettingsSectionTitle("音乐厅卷积 IR 库")
    SettingsNote(
        "合成场馆是参数化模型生成的 IR（混响时间/早期反射/阻尼包络），" +
            "不是实测采样，如实标注；导入的是你自己的 WAV 脉冲响应。" +
            "两者都走既有卷积引擎试听切换，电平由引擎统一标定。" +
            "点选即切换（正在播放也能听对比），点「内置房间」切回" +
            "播放页的 13 个内置房间。",
    )
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CapsuleChip(
            selected = state.irSourceKind ==
                AudioEffectOptions.IR_SOURCE_BUILTIN,
            onClick = viewModel::selectBuiltin,
            label = { Text("内置房间") },
        )
        IrLibrary.SYNTH_VENUES.forEach { venue ->
            CapsuleChip(
                selected = state.irSourceKind ==
                    AudioEffectOptions.IR_SOURCE_SYNTH &&
                    state.irSynthId == venue.id,
                onClick = { viewModel.selectSynthVenue(venue) },
                label = { Text(venue.label) },
            )
        }
    }
    IrLibrary.SYNTH_VENUES.firstOrNull { it.id == state.irSynthId }
        ?.takeIf {
            state.irSourceKind == AudioEffectOptions.IR_SOURCE_SYNTH
        }?.let { venue ->
            SettingsNote("当前合成场馆：${venue.label} · ${venue.hint}")
        }
    SettingsNote(
        "合成场馆不可删除（参数生成、不占文件）；导入的 IR 可以删除。",
    )

    SettingsSectionTitle("导入的 IR（最多 ${com.yieyu.core.player.IrLibraryStore.MAX_IMPORTED} 个）")
    SettingsNote(
        "只收 WAV：PCM 8/16/24/32 位或 float32，单声道/立体声/" +
            "四声道真立体声，时长 0.05..4 秒，文件 ≤16MB。" +
            "导入时校验并把峰值归一化到 -1dBFS 后存储。",
    )
    if (state.imported.isEmpty()) {
        SettingsNote("还没有导入的 IR。")
    } else {
        state.imported.forEach { entry ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = entry.name +
                            if (state.irSourceKind ==
                                AudioEffectOptions.IR_SOURCE_IMPORTED &&
                                state.irImportedId == entry.id
                            ) {
                                "（使用中）"
                            } else {
                                ""
                            },
                        style = MaterialTheme.typography.bodyMedium,
                        color = LocalYieYuTokens.current.onBackground,
                    )
                    Text(
                        text = String.format(
                            Locale.US, "%.1f 秒 · %d 声道 · %d Hz",
                            entry.durationSeconds, entry.channels,
                            entry.sampleRate,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = LocalYieYuTokens.current.onBackgroundVariant,
                    )
                }
                TextButton(onClick = { viewModel.selectImported(entry) }) {
                    Text("试听")
                }
                TextButton(onClick = { viewModel.deleteImported(entry) }) {
                    Text("删除")
                }
            }
        }
    }
    Button(
        onClick = {
            importLauncher.launch(
                arrayOf("audio/wav", "audio/x-wav", "audio/*"),
            )
        },
        enabled = !state.importing,
    ) {
        Text(if (state.importing) "导入中…" else "导入 WAV 脉冲响应")
    }

    Spacer(Modifier.height(8.dp))
    SettingsSectionTitle("动态范围扩展")
    SettingsNote(
        "扩展器（向下压底噪 / 向上恢复冲击）在播放页「更多 → 音效」" +
            "里紧跟多段压缩调节：链路顺序 EQ → 扩展器 → 多段压缩 → " +
            "混响，两者可共存但方向相反，那里有完整标注。",
    )

    state.message?.let { message ->
        Spacer(Modifier.height(8.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = LocalYieYuTokens.current.accent,
        )
    }

    deleteCandidate?.let { profile ->
        AlertDialog(
            onDismissRequest = { deleteCandidate = null },
            title = { Text("删除房间档案？") },
            text = {
                Text(
                    "「${profile.name}」的测量曲线会被删除。" +
                        if (profile.name == state.roomEqProfileName) {
                            "它正在应用中：删除档案不会关掉当前校正，" +
                                "撤销请用上方开关。"
                        } else {
                            ""
                        },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteProfile(profile)
                        deleteCandidate = null
                    },
                ) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { deleteCandidate = null }) {
                    Text("取消")
                }
            },
        )
    }
}

/**
 * 读导入文件（后台线程）：名字取显示名，字节最多读上限+1
 * （超限让 IrLibrary 判定 TOO_LARGE，不把大文件整个读进内存）。
 * 读失败返回空字节，VM 侧按 NOT_WAV 如实报错。
 */
private fun readImportFile(
    context: android.content.Context,
    uri: Uri,
): Pair<String, ByteArray?> {
    var name = "导入的 IR"
    runCatching {
        context.contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) {
                    cursor.getString(index)?.let { name = it }
                }
            }
        }
    }
    val bytes = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val limit = IrLibrary.MAX_IMPORT_BYTES + 1
            val buffer = ByteArray(limit)
            var filled = 0
            while (filled < limit) {
                val read = input.read(buffer, filled, limit - filled)
                if (read <= 0) break
                filled += read
            }
            buffer.copyOf(filled)
        }
    }.getOrNull()
    return name.removeSuffix(".wav").removeSuffix(".WAV") to bytes
}
