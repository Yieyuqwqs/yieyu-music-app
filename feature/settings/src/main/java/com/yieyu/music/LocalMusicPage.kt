package com.yieyu.music

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.launch
import androidx.compose.foundation.clickable
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.ui.tr
import com.yieyu.core.player.LocalMusicViewModel
import com.yieyu.core.ui.AppPrefs


@Composable
internal fun LocalMusicPage(onNavigate: (SettingsPage) -> Unit) {
    val context = LocalContext.current
    val viewModel: LocalMusicViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    val visible = viewModel.visibleSongs(appPrefs.localMinDurationSec, appPrefs.localLosslessOnly)

    val dirPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        uri?.let { uri -> viewModel.scanDirectory(uri) }
    }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        uri?.let { uri -> viewModel.openFile(uri) }
    }

    SettingRows(
        listOf(
            SettingRow.Title(
                id = "local.scan.title",
                text = tr("扫描目录", "Scan folder"),
            ),
            SettingRow.Note(
                id = "local.scan.note",
                text = "只扫你亲手授权的这一个目录（系统目录选择器，持久授权），" +
                    "不申请存储权限、不扫全盘媒体库、不碰授权目录之外的文件。" +
                    "扫描读标题/歌手/专辑/时长/内嵌封面，结果缓存，重启不用重扫。",
            ),
            SettingRow.Info(
                id = "local.dir.info",
                label = "当前目录",
                value = state.dirLabel ?: "还没有选择",
            ),
            SettingRow.Actions(
                id = "local.dir.actions",
                actions = listOf(
                    SettingAction(
                        label = when {
                            state.scanning -> "扫描中…"
                            state.dirLabel == null -> "选择目录并扫描"
                            else -> "更换目录"
                        },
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
                        enabled = !state.scanning,
                        style = SettingActionStyle.BUTTON,
                    ),
                    SettingAction(
                        label = "重新扫描",
                        onClick = viewModel::rescan,
                        visible = state.dirLabel != null,
                        enabled = !state.scanning,
                    ),
                    SettingAction(
                        label = "取消授权",
                        onClick = viewModel::clearDirectory,
                        visible = state.dirLabel != null,
                    ),
                ),
            ),
            SettingRow.Busy(
                id = "local.scanning.busy",
                text = "正在扫描音频文件…",
                visible = state.scanning,
                spinnerSize = 14.dp,
                strokeWidth = 2.dp,
                spacerWidth = 6.dp,
                colored = false,
            ),
            SettingRow.Title(id = "local.filter.title", text = tr("过滤", "Filters")),
            SettingRow.Label(id = "local.minduration.label", text = "最短时长", colored = false),
            SettingRow.Segmented(
                id = "local.minduration.segmented",
                options = listOf("不限", "30 秒", "60 秒"),
                selectedIndex = listOf(0, 30, 60).indexOf(appPrefs.localMinDurationSec)
                    .coerceAtLeast(0),
                onSelect = { index ->
                    AppPrefs.update {
                        it.copy(localMinDurationSec = listOf(0, 30, 60)[index])
                    }
                },
            ),
            SettingRow.Toggle(
                id = "local.lossless.toggle",
                title = "仅无损格式",
                hint = "只显示 flac/wav/ape/alac/dsd/aiff；过滤即时生效，不用重扫",
                checked = appPrefs.localLosslessOnly,
                onChange = { value -> AppPrefs.update { it.copy(localLosslessOnly = value) } },
            ),
            SettingRow.Title(
                id = "local.songs.title",
                text = tr("本地歌曲（${visible.size} 首）", "Local songs (${visible.size})"),
            ),
            SettingRow.Custom(id = "local.message.custom") {
                state.message?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = LocalYieYuTokens.current.accent,
                        modifier = Modifier.clickable { viewModel.consumeMessage() },
                    )
                }
            },
            SettingRow.Note(
                id = "local.empty.note",
                text = "过滤后没有歌曲（共 ${state.songs.size} 首），放宽上面的过滤试试。",
                altText = "还没有本地歌曲：选目录扫描，或打开单个音频文件。",
                useAlt = state.songs.isEmpty(),
                visible = visible.isEmpty(),
            ),
            SettingRow.Custom(id = "local.songs.custom") {
                visible.forEachIndexed { index, song ->
                    LocalSongRow(
                        song = song,
                        onPlay = { viewModel.playAt(visible, index) },
                        onRemove = { viewModel.remove(song) },
                    )
                }
            },
            SettingRow.Actions(
                id = "local.file.actions",
                actions = listOf(
                    SettingAction(
                        label = "打开单个音频文件",
                        onClick = {
                            launchFilePicker(
                                onMissingPicker = {
                                    Toast.makeText(
                                        context,
                                        "这台设备没有可用的文件选择器",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                },
                            ) {
                                // DSD 常被标成 octet-stream，一并放行（选错文件会如实报错）
                                filePicker.launch(
                                    arrayOf("audio/*", "application/octet-stream"),
                                )
                            }
                        },
                    ),
                    SettingAction(
                        label = "清空列表",
                        onClick = viewModel::clearList,
                        visible = state.songs.isNotEmpty(),
                    ),
                ),
            ),
            SettingRow.Note(
                id = "local.note",
                text = "在文件管理器里点音频文件也可以用本 App 打开播放（只读那一个文件）。" +
                    "移除/清空只动列表，不删文件本身。已下载的歌曲在下载页管理。",
            ),
            SettingRow.Custom(id = "local.duplicate.custom") {
                DuplicateSongsSection(
                    localSongs = state.songs,
                    onRemoveLocal = viewModel::remove,
                )
            },
            SettingRow.Actions(
                id = "local.nav.actions",
                actions = listOf(
                    SettingAction(
                        label = "下载设置",
                        onClick = { onNavigate(SettingsPage.DOWNLOAD) },
                    ),
                    SettingAction(
                        label = "缓存设置",
                        onClick = { onNavigate(SettingsPage.CACHE) },
                    ),
                ),
            ),
        ),
    )
}
