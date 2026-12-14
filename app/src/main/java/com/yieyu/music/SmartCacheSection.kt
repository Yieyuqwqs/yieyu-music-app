package com.yieyu.music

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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.SmartCacheNetworkPolicy
import com.yieyu.core.domain.model.SmartCachePolicy
import com.yieyu.core.domain.model.SmartCacheSettings
import com.yieyu.core.ui.CapsuleSegmented
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.rememberRetainedLazyListState

/**
 * 下载页「智能缓存」小板块：常听歌自动离线缓存的全部控制面。
 * 开关/空间上限/网络策略/缓存音质/立即缓存/缓存列表/清空，
 * 占用与状态都是真实数据（引擎状态流），不做假开关。
 */
@Composable
internal fun SmartCacheSection(manager: SmartCacheManager) {
    val settings by manager.settings.collectAsStateWithLifecycle()
    val status by manager.status.collectAsStateWithLifecycle()
    val entries by manager.entries.collectAsStateWithLifecycle()
    var showClearConfirm by remember { mutableStateOf(false) }

    val totalBytes = entries.sumOf { it.sizeBytes }
    val limitBytes = settings.limitBytes

    LazyColumn(
        state = rememberRetainedLazyListState(
            "download:smart-cache",
            itemCount = entries.size + 2,
        ),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "智能离线缓存",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "常听的歌（有效播放满 ${SmartCachePolicy.MIN_PLAY_COUNT} 次）" +
                                "自动缓存到本机，断网或解析失败时用本地文件兜底",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.enabled,
                        onCheckedChange = { enabled ->
                            manager.updateSettings { it.copy(enabled = enabled) }
                        },
                    )
                }

                Spacer(Modifier.height(12.dp))
                Text(
                    text = "已缓存 ${entries.size} 首 · " +
                        "${formatSmartBytes(totalBytes)} / ${settings.limitMb}MB",
                    style = MaterialTheme.typography.labelMedium,
                )
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = {
                        if (limitBytes > 0) {
                            (totalBytes.toFloat() / limitBytes).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "存到应用专属空间",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "开：存 filesDir，系统清缓存/空间不足时不被删，" +
                                "占用计入应用数据；关：存缓存目录，可被系统清理。" +
                                "切换会迁移已有缓存，失败保留原位置；" +
                                "智能离线不计入设置页可清理缓存合计，单独在这里管理",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.storeInFilesDir,
                        onCheckedChange = { inFilesDir ->
                            manager.updateSettings {
                                it.copy(storeInFilesDir = inFilesDir)
                            }
                        },
                    )
                }

                Spacer(Modifier.height(14.dp))
                Text("空间上限", style = MaterialTheme.typography.labelMedium)
                CapsuleSegmented(
                    options = SmartCacheSettings.LIMIT_OPTIONS_MB.map {
                        if (it >= 1024) "${it / 1024}GB" else "${it}MB"
                    },
                    selectedIndex = SmartCacheSettings.LIMIT_OPTIONS_MB
                        .indexOf(settings.limitMb).coerceAtLeast(0),
                    onSelect = { index ->
                        manager.updateSettings {
                            it.copy(limitMb = SmartCacheSettings.LIMIT_OPTIONS_MB[index])
                        }
                    },
                )
                Text(
                    text = "超上限时自动淘汰最久没听的缓存",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(12.dp))
                Text("网络策略", style = MaterialTheme.typography.labelMedium)
                CapsuleSegmented(
                    options = SmartCacheNetworkPolicy.entries.map { it.label },
                    selectedIndex = settings.networkPolicy.ordinal,
                    onSelect = { index ->
                        manager.updateSettings {
                            it.copy(networkPolicy = SmartCacheNetworkPolicy.entries[index])
                        }
                    },
                )
                Text(
                    text = settings.networkPolicy.note,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(12.dp))
                Text("缓存音质", style = MaterialTheme.typography.labelMedium)
                CapsuleSegmented(
                    options = SmartCacheSettings.QUALITY_OPTIONS.map { it.label },
                    selectedIndex = SmartCacheSettings.QUALITY_OPTIONS
                        .indexOf(settings.quality).coerceAtLeast(0),
                    onSelect = { index ->
                        manager.updateSettings {
                            it.copy(quality = SmartCacheSettings.QUALITY_OPTIONS[index])
                        }
                    },
                )
                Text(
                    text = "调高缓存音质后，低于新档的已缓存歌会自动重新缓存升级；" +
                        "播放所选音质高于缓存时联网取高档，断网才用缓存兜底并标注实际音质",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { manager.refreshNow() },
                        enabled = !status.running,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (status.running) "缓存中…" else "立即缓存常听歌")
                    }
                    OutlinedButton(
                        onClick = { showClearConfirm = true },
                        enabled = entries.isNotEmpty(),
                    ) { Text("清空缓存") }
                }

                status.networkBlockReason?.let { reason ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                if (status.running && status.currentTitle != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "正在缓存「${status.currentTitle}」…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                status.message?.let { message ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (entries.isEmpty()) {
            item {
                Text(
                    text = "还没有缓存。多听几遍喜欢的歌，或点上方「立即缓存常听歌」",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            }
        } else {
            item {
                Text(
                    text = "已缓存歌曲",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            itemsIndexed(
                entries,
                key = { _, entry -> entry.identityKey },
            ) { _, entry ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CoverImage(
                        model = entry.song.coverUrl,
                        contentDescription = null,
                        modifier = Modifier.size(44.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = entry.song.title,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${entry.song.artist} · ${entry.song.source.label} · " +
                                "${entry.quality.label} · ${formatSmartBytes(entry.sizeBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = { manager.removeEntry(entry) }) {
                        Icon(
                            imageVector = Icons.Filled.Delete,
                            contentDescription = "删除这首缓存",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空智能缓存？") },
            text = {
                Text(
                    "将删除已缓存的 ${entries.size} 首歌曲文件" +
                        "（${formatSmartBytes(totalBytes)}），不影响收藏、歌单和下载文件。" +
                        "开关开着时常听歌会重新自动缓存。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    manager.clearAll()
                }) { Text("清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("取消") }
            },
        )
    }
}

private fun formatSmartBytes(bytes: Long): String = when {
    bytes <= 0L -> "0MB"
    bytes < 1024L * 1024L -> "%.0fKB".format(bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> "%.1fMB".format(bytes / 1048576.0)
    else -> "%.2fGB".format(bytes / 1073741824.0)
}
