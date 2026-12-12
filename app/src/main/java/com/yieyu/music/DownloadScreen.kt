package com.yieyu.music

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.DownloadState
import com.yieyu.core.domain.model.DownloadTask
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.DownloadedFileInfo
import com.yieyu.core.ui.CapsuleSegmented
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.rememberRetainedLazyListState
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import com.yieyu.core.ui.highlightCombinedClickable

/**
 * 下载页。
 *
 * 目标目录走系统目录选择器（SAF）：不需要存储权限，用户选哪个目录就只能写哪个。
 * 权限要 `takePersistableUriPermission` 才在重启后还记得，否则下次启动就写不进去了。
 */
@Composable
fun DownloadRoute(
    onOpenArtist: (com.yieyu.core.domain.model.Song) -> Unit = {},
    onOpenAlbum: (com.yieyu.core.domain.model.Song) -> Unit = {},
    viewModel: DownloadViewModel = hiltViewModel(),
) {
    val tasks by viewModel.tasks.collectAsStateWithLifecycle()
    val dirLabel by viewModel.dirLabel.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var notice by rememberSaveable { mutableStateOf<String?>(null) }
    val nowPlaying = rememberNowPlaying(viewModel.playbackState)
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var actionSong by remember { mutableStateOf<Song?>(null) }
    var showClearConfirm by rememberSaveable { mutableStateOf(false) }
    // 文件管理：真实文件状态（大小/缺失/未知）+ 多选批量删除
    val fileInfos by viewModel.fileInfos.collectAsStateWithLifecycle()
    var managing by rememberSaveable { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pendingDelete by remember { mutableStateOf<DownloadTask?>(null) }
    var showBatchDeleteConfirm by rememberSaveable { mutableStateOf(false) }
    // 下载页大板块：下载任务 / 智能缓存（小板块在各自页内分层）
    var showSmartCache by rememberSaveable { mutableStateOf(false) }
    // 任务集合/状态/文件名变了才重查目录，下载进度跳动不反复扫 SAF
    val fileProbeKey = tasks.joinToString("|") { "${it.id}:${it.state}:${it.fileName}" }
    LaunchedEffect(fileProbeKey, dirLabel) { viewModel.refreshFileInfos() }
    val deletableIds = tasks
        .filter { it.state == DownloadState.DONE || it.state == DownloadState.FAILED }
        .map { it.id }
        .toSet()
    val presentFiles = fileInfos.values.filter { it.exists }
    val missingCount = tasks.count { task ->
        task.state == DownloadState.DONE &&
            fileInfos[task.id]?.let { !it.exists && it.sizeBytes != null } == true
    }

    // 移除给撤销：重新入队（已下载的文件不删，撤销后可能重新下载一遍）
    fun removeWithUndo(task: DownloadTask) {
        viewModel.remove(task.id)
        scope.showUndoSnackbar(snackbarHostState, "已移除「${task.song.title}」") {
            viewModel.restore(task.song, task.quality)
        }
    }

    fun toggleFavoriteWithUndo(song: Song) {
        val wasFavorite = viewModel.isFavorite(song)
        viewModel.toggleFavorite(song)
        if (wasFavorite) {
            scope.showUndoSnackbar(snackbarHostState, "已取消收藏「${song.title}」") {
                viewModel.toggleFavorite(song)
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val taken = runCatching {
            context.contentResolver.takePersistableUriPermission(uri, flags)
        }.isSuccess
        if (!taken) {
            notice = "系统没有授予长期写入权限，重启 App 后可能需要重选目录"
        }
        viewModel.setTargetDir(uri.toString(), uri.lastPathSegment?.substringAfterLast(':') ?: "已选择目录")
    }

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize()) {
        Text(
            text = "下载",
            style = MaterialTheme.typography.displaySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(start = 20.dp, top = 16.dp),
        )

        CapsuleSegmented(
            options = listOf("下载任务", "智能缓存"),
            selectedIndex = if (showSmartCache) 1 else 0,
            onSelect = { showSmartCache = it == 1 },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )

        if (showSmartCache) {
            SmartCacheSection(manager = viewModel.smartCache)
            return@Column
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = dirLabel ?: DownloadRepository.MSG_NO_DOWNLOAD_DIR,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { picker.launch(null) }) {
                Text(if (dirLabel == null) "选择" else "更换")
            }
        }

        notice?.let { text ->
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
        }

        if (tasks.isEmpty()) {
            CenterHint(text = "还没有下载任务，去歌单或专辑页点「下载全部」")
            return@Column
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = buildString {
                    append("共 ${tasks.size} 项")
                    if (presentFiles.isNotEmpty()) {
                        append(" · 文件 ${presentFiles.size} 个")
                        append(" · ${formatMb(presentFiles.sumOf { it.sizeBytes ?: 0L })}")
                    }
                    if (missingCount > 0) append(" · $missingCount 个文件已不在目录中")
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (!managing && tasks.any { it.state == DownloadState.DONE }) {
                TextButton(onClick = { showClearConfirm = true }) { Text("清空记录") }
            }
            if (deletableIds.isNotEmpty()) {
                TextButton(onClick = {
                    managing = !managing
                    if (!managing) selectedIds = emptySet()
                }) { Text(if (managing) "完成" else "管理文件") }
            }
        }

        if (managing) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "已选 ${selectedIds.size} 个（进行中/暂停的受保护，不可选）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { selectedIds = deletableIds }) { Text("全选可删") }
                TextButton(
                    onClick = { showBatchDeleteConfirm = true },
                    enabled = selectedIds.isNotEmpty(),
                ) {
                    Text("删除所选", color = MaterialTheme.colorScheme.error)
                }
            }
        }

        LazyColumn(
            state = rememberRetainedLazyListState(
                "download:tasks",
                itemCount = tasks.size,
            ),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(
                tasks,
                key = { index, task -> "${task.id}#$index" },
                contentType = { _, _ -> "download" },
            ) { _, task ->
                DownloadRow(
                    task = task,
                    fileInfo = fileInfos[task.id],
                    managing = managing,
                    checked = task.id in selectedIds,
                    onCheckedChange = { checked ->
                        selectedIds = if (checked) {
                            selectedIds + task.id
                        } else {
                            selectedIds - task.id
                        }
                    },
                    onOpenFile = { uri ->
                        val opened = runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(android.net.Uri.parse(uri), "audio/*")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                },
                            )
                        }.isSuccess
                        if (!opened) notice = "打不开这个文件（没有可用的播放器或授权失效）"
                    },
                    onDeleteFile = { pendingDelete = task },
                    highlighted = nowPlaying.highlighted(task.song),
                    buffering = nowPlaying.buffering(task.song),
                    onOpenArtist = onOpenArtist,
                    onOpenAlbum = onOpenAlbum,
                    onPause = { viewModel.pause(task.id) },
                    onResume = { viewModel.resume(task.id) },
                    onRemove = { removeWithUndo(task) },
                    onClickMore = { actionSong = task.song },
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }
    SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp, vertical = 12.dp),
    )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空已完成的下载？") },
            text = { Text("只清列表记录，不会删除已下载的文件；删文件用「管理文件」。") },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    viewModel.clearFinished()
                }) { Text("清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("取消") }
            },
        )
    }

    pendingDelete?.let { task ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除这个下载文件？") },
            text = {
                Text(
                    "将删除「${task.song.title}」的文件并移除任务，无法撤销。" +
                        "文件在下载目录里：${dirLabel ?: "未选择"}",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    viewModel.deleteFiles(listOf(task.id)) { deleted ->
                        notice = if (deleted > 0) {
                            "已删除文件"
                        } else {
                            "没能删除（目录授权可能失效），任务已保留"
                        }
                    }
                }) { Text("删除文件", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
        )
    }

    if (showBatchDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showBatchDeleteConfirm = false },
            title = { Text("删除所选 ${selectedIds.size} 个文件？") },
            text = { Text("只删已完成/失败任务的文件并移除任务，无法撤销；进行中和暂停的不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    showBatchDeleteConfirm = false
                    val ids = selectedIds
                    selectedIds = emptySet()
                    managing = false
                    viewModel.deleteFiles(ids) { deleted ->
                        notice = "已删除 $deleted 个文件" +
                            if (deleted < ids.size) "，${ids.size - deleted} 个没删掉已保留" else ""
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showBatchDeleteConfirm = false }) { Text("取消") }
            },
        )
    }

    SongActionsHost(
        song = actionSong,
        isFavorite = actionSong?.let { viewModel.isFavorite(it) } ?: false,
        onDismiss = { actionSong = null },
        onPlayNext = viewModel::playNext,
        onEnqueue = viewModel::enqueue,
        onToggleFavorite = ::toggleFavoriteWithUndo,
        // 已经在下载列表里了，不再给「下载」假入口
        onDownload = null,
        onOpenArtist = onOpenArtist,
        onOpenAlbum = onOpenAlbum,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DownloadRow(
    task: DownloadTask,
    fileInfo: DownloadedFileInfo? = null,
    managing: Boolean = false,
    checked: Boolean = false,
    onCheckedChange: (Boolean) -> Unit = {},
    onOpenFile: (String) -> Unit = {},
    onDeleteFile: () -> Unit = {},
    highlighted: Boolean = false,
    buffering: Boolean = false,
    onOpenArtist: (Song) -> Unit = {},
    onOpenAlbum: (Song) -> Unit = {},
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRemove: () -> Unit,
    onClickMore: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = if (highlighted) 0.92f else 0.82f),
        modifier = modifier.highlightCombinedClickable(shape = RoundedCornerShape(16.dp),
            onClick = { onClickMore?.invoke() },
            onLongClick = onClickMore?.let { more ->
                {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    more()
                }
            },
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (managing) {
                val deletable = task.state == DownloadState.DONE ||
                    task.state == DownloadState.FAILED
                Checkbox(
                    checked = checked && deletable,
                    onCheckedChange = if (deletable) onCheckedChange else null,
                    enabled = deletable,
                )
            }
            Box {
                CoverImage(
                    model = task.song.coverUrl,
                    contentDescription = null,
                    modifier = Modifier.size(44.dp),
                    shape = RoundedCornerShape(10.dp),
                )
                if (buffering) {
                    CircularProgressIndicator(
                        modifier = Modifier.align(Alignment.BottomEnd).size(16.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = task.song.title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (highlighted) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (highlighted) Modifier.basicMarquee() else Modifier,
                )
                com.yieyu.core.ui.ArtistAlbumText(
                    song = task.song,
                    onOpenArtist = onOpenArtist,
                    onOpenAlbum = onOpenAlbum,
                )
                Text(
                    text = "${qualityText(task)} · ${stateText(task)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                fileInfoText(task, fileInfo)?.let { info ->
                    Text(
                        text = info,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (fileInfo?.exists == false &&
                            fileInfo.sizeBytes != null &&
                            task.state == DownloadState.DONE
                        ) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (task.state == DownloadState.RUNNING || task.state == DownloadState.PAUSED) {
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { task.safeProgress },
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                task.error?.let { error ->
                    Text(
                        text = error,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            // 触控区 48dp、按钮间留 4dp 间隔（以前 36dp 贴在一起，暂停/移除极易误触）
            when (task.state) {
                DownloadState.RUNNING -> IconButton(onClick = onPause, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Filled.Pause, contentDescription = "暂停", modifier = Modifier.size(18.dp))
                }
                DownloadState.PAUSED, DownloadState.FAILED -> IconButton(onClick = onResume, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = "继续", modifier = Modifier.size(18.dp))
                }
                else -> Unit
            }
            if (!managing &&
                (task.state == DownloadState.DONE || task.state == DownloadState.FAILED)
            ) {
                fileInfo?.documentUri?.let { uri ->
                    Spacer(Modifier.width(4.dp))
                    IconButton(onClick = { onOpenFile(uri) }, modifier = Modifier.size(48.dp)) {
                        Icon(
                            imageVector = Icons.Filled.OpenInNew,
                            contentDescription = "打开文件定位",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Spacer(Modifier.width(4.dp))
                IconButton(onClick = onDeleteFile, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = "删除文件",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Spacer(Modifier.width(4.dp))
            IconButton(onClick = onRemove, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "移除任务",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
            if (onClickMore != null) {
                Spacer(Modifier.width(4.dp))
                IconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onClickMore()
                    },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = "更多操作",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

private fun stateText(task: DownloadTask): String = when (task.state) {
    DownloadState.QUEUED -> "排队中"
    DownloadState.RUNNING -> if (task.totalBytes > 0) {
        "${(task.safeProgress * 100).toInt()}% （${formatMb(task.bytesDownloaded)}/${formatMb(task.totalBytes)}）"
    } else {
        "下载中 ${formatMb(task.bytesDownloaded)}"
    }
    DownloadState.PAUSED -> "已暂停 ${(task.safeProgress * 100).toInt()}%"
    DownloadState.DONE -> "已完成 ${formatMb(task.bytesDownloaded)}"
    DownloadState.FAILED -> "失败"
}

private fun formatMb(bytes: Long): String = if (bytes <= 0) "0M" else "%.1fM".format(bytes / 1048576.0)

/** 进度钳到 0..1 且挡 NaN，百分比不会显示成 137% 或 NaN% */
private val DownloadTask.safeProgress: Float
    get() = progress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f

/**
 * 音质展示：解析服务实际给的音质与请求不一致时明说，
 * 否则用户选了 FLAC、下到 320k 还以为是无损。
 */
/**
 * 请求档 vs 实际档：还没解析过只显示请求档（入队时定的下载音质），
 * 解析后如实显示服务端实际给的档位，降档不藏着。
 */
private fun qualityText(task: DownloadTask): String {
    val actual = task.actualQuality
    return when {
        actual == null -> "请求 ${task.quality.label}"
        actual == task.quality -> actual.label
        else -> "请求 ${task.quality.label} → 实际 ${actual.label}"
    }
}

/**
 * 真实文件状态一行：文件名 + 磁盘大小；文件被手动删了如实说缺失，
 * 目录查不到说未知，不拿任务记录的字节数冒充磁盘现状。
 */
private fun fileInfoText(task: DownloadTask, info: DownloadedFileInfo?): String? {
    if (task.state != DownloadState.DONE && task.state != DownloadState.FAILED) return null
    val name = info?.fileName ?: task.fileName ?: return null
    // sizeBytes 是跨模块 public 属性，when 条件里判空后不能智能转换，用 let 绑定
    return info?.let { current ->
        current.sizeBytes?.let { size ->
            if (!current.exists) {
                "$name · 文件已不在下载目录中"
            } else {
                "$name · ${formatMb(size)}"
            }
        } ?: "$name · 大小未知（目录未授权或查不到）"
    } ?: "$name · 大小未知（目录未授权或查不到）"
}
