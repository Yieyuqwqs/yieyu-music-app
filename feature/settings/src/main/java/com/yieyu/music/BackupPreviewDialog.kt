package com.yieyu.music

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.repository.BackupImportStrategy
import com.yieyu.core.domain.repository.BackupPreview


/** 备份导入预览：内容清单 + 合并/覆盖策略选择，确认副作用由调用处处理 */
@Composable
internal fun BackupPreviewDialog(
    preview: BackupPreview,
    strategyName: String,
    onStrategyChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (BackupImportStrategy) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导入备份？") },
        text = {
            Column {
                Text(
                    backupPreviewText(preview),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(12.dp))
                BackupStrategyRow(
                    selected = strategyName == BackupImportStrategy.MERGE.name,
                    title = "合并（推荐）",
                    subtitle = "收藏/歌单/最近取并集，同名歌单合并曲目；本机设置与主题不变",
                    onClick = { onStrategyChange(BackupImportStrategy.MERGE.name) },
                )
                BackupStrategyRow(
                    selected = strategyName == BackupImportStrategy.OVERWRITE.name,
                    title = "覆盖",
                    subtitle = "资料库整体替换为备份内容，设置/主题/预设/字体选择也一并恢复（背景图与视频壁纸保留本机的）",
                    onClick = { onStrategyChange(BackupImportStrategy.OVERWRITE.name) },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val chosen = BackupImportStrategy.entries
                    .firstOrNull { it.name == strategyName } ?: BackupImportStrategy.MERGE
                onConfirm(chosen)
            }) { Text("确认导入") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
