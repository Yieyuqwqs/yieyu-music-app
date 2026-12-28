package com.yieyu.music

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.network.backup.LxPlaylistImport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yieyu.core.domain.util.readBytesCapped

/** LX Music（洛雪）歌单/备份文件导入区块：导入页与备份页共用同一入口，
 * 状态在 [LibraryExtrasViewModel] 里只有一份，两处看到的预览一致。 */
@Composable
fun LxImportSection(
    viewModel: LibraryExtrasViewModel,
    onMessage: (String) -> Unit,
    showPasteHint: Boolean = false,
) {
    val state by viewModel.lxImportState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val failure = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        input.readBytesCapped(
                            LxPlaylistImport.MAX_FILE_BYTES,
                            "文件太大了，不像 LX Music 的歌单/备份文件",
                        )
                    } ?: error("打不开这个文件")
                    viewModel.previewLxImport(bytes, lxFallbackName(context, uri))
                }.exceptionOrNull()
            }
            busy = false
            failure?.let { onMessage(it.message ?: "LX 文件导入失败") }
        }
    }

    Column {
        Text(
            "LX Music 歌单 / 备份文件",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            "选 LX Music（洛雪）导出的单歌单文件（.json / .lxmc）或全部数据备份，" +
                "预览后同步合并：收藏进收藏、同名歌单合并曲目、新歌单才新建，" +
                "重复导入只补新歌。只带歌单与收藏，LX 的设置与自定义音源脚本不导入；" +
                "咪咕/本地来源本 App 没有对应平台，会跳过并明示首数。" +
                ("也可以把 LX 导出的 JSON 直接粘到下方输入框。".takeIf { showPasteHint } ?: ""),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = { filePicker.launch(arrayOf("*/*")) },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            busy.takeIf { it }?.let { _ ->
                CircularProgressIndicator(modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("解析中…")
            } ?: Text("选 LX 导出文件导入")
        }

        when (val current = state) {
            is LxImportUiState.Failed -> {
                Spacer(Modifier.height(10.dp))
                Text(
                    current.reason,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            is LxImportUiState.Preview -> {
                val data = current.data
                Spacer(Modifier.height(12.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            data.formatLabel,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "歌单 ${data.playlists.size} 个 · ${data.playlistSongCount} 首" +
                                " · 收藏 ${data.favorites.size} 首",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(8.dp))
                        data.playlists.take(8).forEach { playlist ->
                            Text(
                                "· ${playlist.name}（${playlist.songs.size} 首）",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        (data.playlists.size > 8).takeIf { it }?.let { _ ->
                            Text(
                                "… 等 ${data.playlists.size} 个歌单",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        (data.qqStrMediaMidDiffCount > 0).takeIf { it }?.let { _ ->
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "QQ 歌曲 ${data.qqStrMediaMidCount} 首带 strMediaMid" +
                                    "（${data.qqStrMediaMidDiffCount} 首与 songmid 不同）；" +
                                    "歌曲引用按 songmid 导入匹配，strMediaMid 本 App " +
                                    "暂无对应字段保存。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        (data.unsupportedCount > 0 || data.skippedCount > 0).takeIf { it }?.let { _ ->
                            Spacer(Modifier.height(8.dp))
                            Text(
                                buildString {
                                    (data.unsupportedCount > 0).takeIf { it }?.let { _ ->
                                        append(
                                            "${data.unsupportedCount} 首咪咕/本地来源" +
                                                "本 App 没有对应平台，将跳过。",
                                        )
                                    }
                                    (data.skippedCount > 0).takeIf { it }?.let { _ ->
                                        append("${data.skippedCount} 首字段残缺，将跳过。")
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Spacer(Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = {
                                    viewModel.confirmLxImport()?.let(onMessage)
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("同步合并导入") }
                            OutlinedButton(onClick = { viewModel.resetLxImport() }) {
                                Text("取消")
                            }
                        }
                    }
                }
            }
            LxImportUiState.Idle -> Unit
        }
    }
}

/** 歌单没名字时的兜底名：用文件名（去扩展名），拿不到就用通用名 */
private fun lxFallbackName(context: Context, uri: Uri): String {
    val displayName = runCatching {
        context.contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
        )?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            index.takeIf { it >= 0 && cursor.moveToFirst() }
                ?.let { cursor.getString(it) }
        }
    }.getOrNull()
    return displayName
        ?.substringBeforeLast('.')
        ?.trim()
        ?.take(100)
        ?.takeIf { it.isNotBlank() }
        ?: "LX 导入歌单"
}
