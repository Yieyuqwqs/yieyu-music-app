package com.yieyu.music

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.UserPlaylist

/** 列表多选的共享件（收藏页 / 歌单详情共用；下载页有自己的文件多选）。长按任意一行进入多选，点按切换选中，
 * 底部条计数 + 批量动作 + 取消。选中集纯逻辑在 domain SongSelection，这里只管呈现。 */

/** 多选底部条：已选计数 / 全选 / 批量动作（调用方给） / 取消 */
@Composable
internal fun SongSelectionBar(
    selectedCount: Int,
    totalCount: Int,
    onSelectAll: () -> Unit,
    onCancel: () -> Unit,
    actions: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "已选 $selectedCount / $totalCount 首",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onSelectAll,
                    enabled = selectedCount < totalCount,
                ) { Text("全选") }
                TextButton(onClick = onCancel) { Text("取消") }
            }
            Row {
                actions()
            }
        }
    }
}

/** 批量加入歌单：选已有歌单或新建（一步到位，真的把歌加进去） */
@Composable
internal fun BatchAddToPlaylistDialog(
    songCount: Int,
    playlists: List<UserPlaylist>,
    onDismiss: () -> Unit,
    onPick: (UserPlaylist) -> Unit,
    onCreate: (String) -> Unit,
) {
    var creating by rememberSaveable { mutableStateOf(false) }
    var newName by rememberSaveable { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("把 $songCount 首加入歌单") },
        text = {
            Column(
                Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                (playlists.isEmpty() && !creating).takeIf { it }?.let { _ ->
                    Text(
                        text = "还没有歌单，先建一个",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                playlists.forEach { playlist ->
                    TextButton(onClick = { onPick(playlist) }) {
                        Text("${playlist.name} · ${playlist.songs.size} 首")
                    }
                }
                creating.takeIf { it }?.let { _ ->
                    val focusRequester = remember { FocusRequester() }
                    LaunchedEffect(Unit) { focusRequester.requestFocus() }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it.take(50) },
                        singleLine = true,
                        label = { Text("新歌单名") },
                        modifier = Modifier.focusRequester(focusRequester),
                    )
                }
            }
        },
        confirmButton = {
            creating.takeIf { it }?.let { _ ->
                TextButton(
                    onClick = { onCreate(newName) },
                    enabled = newName.isNotBlank(),
                ) { Text("创建并加入") }
            } ?: TextButton(onClick = { creating = true }) {
                Text("新建歌单")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
