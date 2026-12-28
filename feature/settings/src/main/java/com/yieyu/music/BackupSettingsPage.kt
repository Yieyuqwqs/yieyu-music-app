package com.yieyu.music

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import com.yieyu.core.domain.repository.BackupImportStrategy
import com.yieyu.core.domain.repository.BackupPreview
import com.yieyu.core.domain.repository.BackupRepository
import com.yieyu.core.ui.LocalYieYuTokens
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yieyu.core.ui.settingsErrorMessage
import com.yieyu.core.domain.util.readBytesCapped


@Composable
internal fun BackupSettingsPage(viewModel: SettingsViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tokens = LocalYieYuTokens.current
    var preview by remember { mutableStateOf<BackupPreview?>(null) }
    var strategy by rememberSaveable { mutableStateOf(BackupImportStrategy.MERGE.name) }
    var busy by remember { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val text = viewModel.exportBackupText()
                    context.contentResolver.openOutputStream(uri, "wt")?.use { output ->
                        output.write(text.toByteArray(Charsets.UTF_8))
                    } ?: error("打不开这个文件")
                }
            }
            busy = false
            message = "备份已导出".takeIf { result.isSuccess }
                ?: settingsErrorMessage(
                    "备份没导出成功：换个位置或检查存储空间再试",
                    result.exceptionOrNull(),
                )
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        input.readBytesCapped(
                            BackupRepository.MAX_BACKUP_BYTES,
                            BackupRepository.MSG_FILE_TOO_LARGE,
                        )
                    } ?: error("打不开这个文件")
                    viewModel.previewBackup(bytes.toString(Charsets.UTF_8)).getOrThrow()
                }
            }
            busy = false
            result.onSuccess { preview = it }
                .onFailure {
                    message = settingsErrorMessage(
                        "这个文件读不了或不是备份文件，换一个备份文件再试",
                        it,
                    )
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }
        }
    }

    SettingRows(
        listOf(
            SettingRow.Title(id = "backup.export.title", text = "导出"),
            SettingRow.Note(
                id = "backup.export.note",
                text = "把收藏、歌单、最近播放、播放/音效设置与预设（含头追踪/个人HRTF/动态范围扩展/房间EQ与档案/IR来源）、" +
                    "主题与字体选择、问候昵称、界面与桌面歌词（含版式/对齐/第二行）、" +
                    "番茄专注设置与记录、流量历史聚合、敲击切歌与空间声场、智能缓存/音乐闹钟/歌词校准设置导出为单个文件；" +
                    "导入的 IR 文件会内嵌（单个≤4MB、总量≤8MB，超限的跳过并在导入预览里明示）；" +
                    "文件带格式版本与校验和，损坏会被拒绝。与资料库页的备份是同一份数据。",
            ),
            SettingRow.Note(
                id = "backup.exclude.note",
                text = "不会导出：夜雨解析地址与密钥、卡密、cookie/登录态、背景图/视频壁纸/字体文件、" +
                    "下载任务与目录授权、播放队列、听歌统计、智能缓存与录音文件本体。",
            ),
            SettingRow.Action(
                id = "backup.export.action",
                action = SettingAction(
                    label = "导出备份文件",
                    onClick = {
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.CHINA)
                            .format(Date())
                        launchFilePicker(
                            onMissingPicker = {
                                message = "这台设备没有可用的文件选择器，无法导出"
                            },
                        ) { exportLauncher.launch("yieyu-backup-$stamp.json") }
                    },
                    enabled = !busy,
                    style = SettingActionStyle.BUTTON,
                    fullWidth = true,
                ),
            ),
            SettingRow.Title(id = "backup.restore.title", text = "恢复"),
            SettingRow.Note(
                id = "backup.restore.note",
                text = "导入时先预览内容，再选合并还是覆盖。",
            ),
            SettingRow.Action(
                id = "backup.import.action",
                action = SettingAction(
                    label = "从备份文件导入",
                    onClick = {
                        launchFilePicker(
                            onMissingPicker = {
                                message = "这台设备没有可用的文件选择器，无法导入"
                            },
                        ) { importLauncher.launch(arrayOf("*/*")) }
                    },
                    enabled = !busy,
                    style = SettingActionStyle.OUTLINED,
                    fullWidth = true,
                ),
            ),
            SettingRow.Busy(
                id = "backup.busy",
                text = "处理中…",
                visible = busy,
            ),
            SettingRow.Custom(id = "backup.message.custom") {
                message?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = tokens.accent)
                }
            },
            SettingRow.Custom(id = "backup.preview.custom") {
                preview?.let { currentPreview ->
                    BackupPreviewDialog(
                        preview = currentPreview,
                        strategyName = strategy,
                        onStrategyChange = { strategy = it },
                        onDismiss = {
                            preview = null
                            viewModel.discardBackup()
                        },
                        onConfirm = { chosen ->
                            preview = null
                            viewModel.applyBackup(chosen)
                                .onSuccess {
                                    message = "已合并导入备份".takeIf {
                                        chosen == BackupImportStrategy.MERGE
                                    } ?: "已覆盖恢复备份"
                                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                                }
                                .onFailure {
                                    message = settingsErrorMessage(
                                        "备份没恢复成功：本机数据没动，重新导入再试",
                                        it,
                                    )
                                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                                }
                        },
                    )
                }
            },
        ),
    )
}
