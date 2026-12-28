package com.yieyu.music

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.DownloadNameTemplate
import kotlinx.coroutines.launch


@Composable
internal fun DownloadPage(state: SettingsUiState, viewModel: SettingsViewModel) {
    val context = LocalContext.current
    val dirPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val taken = runCatching {
            context.contentResolver.takePersistableUriPermission(uri, flags)
        }.isSuccess
        taken.takeUnless { it }?.let { _ ->
            Toast.makeText(
                context,
                "系统没有授予长期写入权限，重启 App 后可能需要重选目录",
                Toast.LENGTH_LONG,
            ).show()
        }
        viewModel.onDownloadDir(
            uri.toString(),
            uri.lastPathSegment?.substringAfterLast(':') ?: "已选择目录",
        )
    }

    SettingRows(
        listOf(
            SettingRow.Title(id = "download.path.title", text = "下载路径"),
            SettingRow.Info(
                id = "download.dir.info",
                label = "当前下载目录",
                value = state.downloadDirLabel ?: "还没有选择下载目录",
            ),
            SettingRow.Note(
                id = "download.dir.note",
                text = "走系统目录选择器授权，不需要存储权限；下载页选的也是同一个目录。",
            ),
            SettingRow.Actions(
                id = "download.dir.actions",
                actions = listOf(
                    SettingAction(
                        label = "更换目录",
                        altLabel = "选择下载目录",
                        useAlt = state.downloadDirLabel == null,
                        onClick = {
                            launchFilePicker(
                                onMissingPicker = {
                                    Toast.makeText(
                                        context,
                                        "这台设备没有可用的目录选择器",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                },
                            ) { dirPicker.launch(null) }
                        },
                        style = SettingActionStyle.BUTTON,
                    ),
                    SettingAction(
                        label = "清除",
                        onClick = { viewModel.onDownloadDir(null, null) },
                        visible = state.downloadDirLabel != null,
                    ),
                ),
            ),
            SettingRow.Title(id = "download.quality.title", text = "下载音质"),
            SettingRow.Note(
                id = "download.quality.note",
                text = "与播放音质完全独立：播放切档不影响下载，下载设高档也不费播放流量。" +
                    "这里是默认音质，也是歌曲三点菜单里「上次选择」的那一份——" +
                    "在菜单里选了哪档，这里就变成哪档；「下载全部」按这里的档位入队。" +
                    "只影响之后入队的下载；服务端实际给的档位会在下载列表如实显示",
            ),
            SettingRow.Segmented(
                id = "download.quality.segmented",
                options = AudioQuality.entries.map { it.label },
                selectedIndex = AudioQuality.entries.indexOf(state.downloadQuality),
                onSelect = { viewModel.onDownloadQuality(AudioQuality.entries[it]) },
            ),
            SettingRow.Message(
                id = "download.quality.message",
                state = state,
                anchor = SettingsMessageAnchor.DOWNLOAD,
            ),
            SettingRow.Title(id = "download.rules.title", text = "文件命名与下载规则"),
            SettingRow.Note(
                id = "download.rules.note",
                text = "命名模板只影响之后开始的下载，已下载/已命名的文件不改名（断点续传要对上原文件）。" +
                    "文件名末尾恒带 [平台-id 音质] 唯一后缀，防同名不同歌、同一首不同音质互相覆盖。",
            ),
            SettingRow.Segmented(
                id = "download.name.segmented",
                options = DownloadNameTemplate.entries.map { it.label },
                selectedIndex = DownloadNameTemplate.entries
                    .indexOf(state.downloadRules.nameTemplate),
                onSelect = {
                    viewModel.onDownloadRules(
                        state.downloadRules.copy(
                            nameTemplate = DownloadNameTemplate.entries[it],
                        ),
                    )
                },
            ),
            SettingRow.Note(
                id = "download.concurrent.note",
                text = "同时下载几首：弱网建议 1 首，多开会互相抢带宽。调大后排队任务立即开跑。",
            ),
            SettingRow.Segmented(
                id = "download.concurrent.segmented",
                options = listOf("1 首", "2 首", "3 首"),
                selectedIndex = state.downloadRules.maxConcurrent - 1,
                onSelect = {
                    viewModel.onDownloadRules(
                        state.downloadRules.copy(maxConcurrent = it + 1),
                    )
                },
            ),
            SettingRow.Toggle(
                id = "download.wifi.toggle",
                title = "仅 WiFi / 有线下载",
                hint = "在移动网络下排队等待，WiFi 回来自动开始；在任务开始时判定，" +
                    "已经开始下载的不会中途掐断。暂停、继续、重试仍在下载页操作",
                checked = state.downloadRules.wifiOnly,
                onChange = {
                    viewModel.onDownloadRules(state.downloadRules.copy(wifiOnly = it))
                },
            ),
        ),
    )
}
