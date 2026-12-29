package com.yieyu.music

import android.app.WallpaperManager
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Label
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Wallpaper
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.ListeningStatsLogic
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.util.LyricWallpaperPlan
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.ui.CapsuleSegmented
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.rememberRetainedLazyListState
import kotlinx.coroutines.launch
import com.yieyu.core.player.LocalSongReader

/** 创作工具大板块：年度报告 / 铃声剪辑 / 标签编辑 / 歌词壁纸 / 转码。组织方式按「大板块 → 小板块」：
 * 进来先看到五张工具卡，点开才是各自的子页，子页内再分小节。不把五件事塞进一页。 */

enum class CreativeTool(val title: String, val subtitle: String) {
    ANNUAL_REPORT("年度听歌报告", "本地统计生成分享图"),
    RINGTONE("铃声剪辑", "截片段 · 淡入淡出 · 设铃声"),
    TAG_EDIT("标签 / 封面编辑", "MP3 / FLAC 写回或导出副本"),
    LYRIC_WALLPAPER("歌词壁纸", "歌词行 + 封面生成壁纸"),
    TRANSCODE("格式转码", "本地文件转 M4A / WAV"),
}

@Composable
fun CreativeToolsPage(
    onMessage: (String) -> Unit,
    viewModel: CreativeToolsViewModel = hiltViewModel(),
) {
    var toolName by rememberSaveable { mutableStateOf<String?>(null) }
    val tool = CreativeTool.entries.firstOrNull { it.name == toolName }
    val state by viewModel.state.collectAsStateWithLifecycle()

    // VM 的一次性消息转交资料库页 Snackbar
    LaunchedEffect(state.message) {
        state.message?.let {
            onMessage(it)
            viewModel.consumeMessage()
        }
    }

    // 成品导出：系统保存对话框（用户选位置，不偷偷写进某个目录）
    val exportMime = state.pendingExport?.mimeType ?: "*/*"
    val exportLauncher = rememberLauncherForActivityResult(
        remember(exportMime) { ActivityResultContracts.CreateDocument(exportMime) },
    ) { uri ->
        uri?.let { viewModel.exportPendingTo(it) }
        (uri == null).takeIf { it }?.let {
            onMessage("已取消保存，成品还在下方，可重新保存或放弃")
        }
    }

    BackHandler(enabled = tool != null) { toolName = null }

    Column(Modifier.fillMaxSize()) {
        (tool == null).takeIf { it }?.let {
            CreativeToolsHome(onOpen = { toolName = it.name })
        }
        tool?.let { tool ->
            Row(
                modifier = Modifier.fillMaxWidth()
                    .padding(start = 4.dp, end = 16.dp, top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { toolName = null }) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回创作工具",
                    )
                }
                Column {
                    Text(
                        tool.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        tool.subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Box(Modifier.weight(1f)) {
                when (tool) {
                    CreativeTool.ANNUAL_REPORT -> AnnualReportPage(viewModel)
                    CreativeTool.RINGTONE -> RingtonePage(viewModel, onMessage)
                    CreativeTool.TAG_EDIT -> TagEditPage(viewModel, onMessage)
                    CreativeTool.LYRIC_WALLPAPER -> LyricWallpaperPage(viewModel)
                    CreativeTool.TRANSCODE -> TranscodePage(viewModel, onMessage)
                }
            }
        }

        // 长任务状态条：进度 + 取消，任何子页都看得见
        state.busyLabel?.let { label ->
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                modifier = Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            label + (state.progress?.let {
                                " ${(it * 100).toInt()}%"
                            } ?: ""),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { viewModel.cancelBusy() }) {
                            Text("取消")
                        }
                    }
                    state.progress?.let { progress ->
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }

        // 待导出成品条
        state.pendingExport?.let { pending ->
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f),
                modifier = Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Row(
                    Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "成品已生成",
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Text(
                            pending.suggestedName,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(onClick = { viewModel.discardPendingExport() }) {
                        Text("放弃")
                    }
                    Button(onClick = { exportLauncher.launch(pending.suggestedName) }) {
                        Text("保存到…")
                    }
                }
            }
        }
    }
}

@Composable
private fun CreativeToolsHome(onOpen: (CreativeTool) -> Unit) {
    val icons = mapOf(
        CreativeTool.ANNUAL_REPORT to Icons.Filled.BarChart,
        CreativeTool.RINGTONE to Icons.Filled.NotificationsActive,
        CreativeTool.TAG_EDIT to Icons.Filled.Label,
        CreativeTool.LYRIC_WALLPAPER to Icons.Filled.Wallpaper,
        CreativeTool.TRANSCODE to Icons.Filled.SwapHoriz,
    )
    LazyColumn(
        state = rememberRetainedLazyListState("creative:home"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Text(
                "都只处理本机数据：统计不上传，文件不联网，处理完由你决定存到哪。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            )
        }
        items(CreativeTool.entries, key = { it.name }) { tool ->
            Surface(
                onClick = { onOpen(tool) },
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.padding(horizontal = 18.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = icons.getValue(tool),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp),
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            tool.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            tool.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

// 年度听歌报告

@Composable
private fun AnnualReportPage(viewModel: CreativeToolsViewModel) {
    val stats by viewModel.statsSnapshot.collectAsStateWithLifecycle()
    val years = remember(stats) { viewModel.reportYears() }
    var year by rememberSaveable(years) {
        mutableIntStateOf(years.firstOrNull() ?: 2026)
    }
    val report = remember(stats, year) { viewModel.annualReport(year) }
    val accentArgb = LocalYieYuTokens.current.accent.toArgb()

    // 分享图与预览同一张：数据或年份变了才重渲染，不逐帧画
    val bitmap by produceState<Bitmap?>(null, report, accentArgb) {
        value = report.hasData.takeIf { it }?.let {
            viewModel.renderReportBitmap(report, accentArgb)
        }
    }

    LazyColumn(
        state = rememberRetainedLazyListState("creative:annual"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        (years.size > 1).takeIf { it }?.let {
            item {
                CapsuleSegmented(
                    options = years.map { "${it}年" },
                    selectedIndex = years.indexOf(year).coerceAtLeast(0),
                    onSelect = { year = years[it] },
                )
            }
        }
        report.hasData.takeUnless { it }?.let {
            item {
                CreativeCard {
                    Text(
                        "${year}年还没有听歌记录",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "报告只用本机逐日统计生成，不编造数字。听满一首歌" +
                            "（或连续 30 秒）后，这里就有你的年度报告了。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        report.hasData.takeIf { it }?.let {
            item {
                CreativeCard {
                    Text(
                        "听了 ${formatReportDuration(report.listenedMs)} · " +
                            "有效播放 ${report.playCount} 次 · " +
                            "${report.activeDays} 天有歌陪伴",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        listOfNotNull(
                            "最长连续收听 ${report.longestStreakDays} 天",
                            report.busiestMonthIndex.takeIf { it >= 0 }
                                ?.let { " · 听得最多的是 ${it + 1} 月" },
                            " · 今年听过 ${report.distinctSongsHeard} 首不同的歌",
                        ).joinToString(""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "口径：时长/次数/天数按逐日记录；歌曲与歌手榜是" +
                            "今年听过歌曲的累计播放次数（本地统计没有逐年拆分）。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item {
                val preview = bitmap
                Box(
                    Modifier.fillMaxWidth()
                        .aspectRatio(
                            CreativeImageRenderer.REPORT_WIDTH.toFloat() /
                                CreativeImageRenderer.REPORT_HEIGHT,
                        )
                        .clip(RoundedCornerShape(18.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    preview?.let { shown ->
                        Image(
                            bitmap = shown.asImageBitmap(),
                            contentDescription = "${year}年度听歌报告预览",
                            contentScale = ContentScale.FillBounds,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    (preview == null).takeIf { it }?.let {
                        CircularProgressIndicator()
                    }
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = {
                            bitmap?.let {
                                viewModel.shareImage(it, "YieYuMusic-${year}年度报告")
                            }
                        },
                        enabled = bitmap != null,
                        modifier = Modifier.weight(1f),
                    ) { Text("分享报告图") }
                    OutlinedButton(
                        onClick = {
                            bitmap?.let {
                                viewModel.saveImage(it, "YieYuMusic-${year}年度报告")
                            }
                        },
                        enabled = bitmap != null,
                        modifier = Modifier.weight(1f),
                    ) { Text("保存到相册") }
                }
            }
        }
    }
}

fun formatReportDuration(ms: Long): String {
    val hours = ms / 3_600_000.0
    return when {
        hours >= 100 -> "${hours.toInt()} 小时"
        hours >= 1 -> String.format(java.util.Locale.CHINA, "%.1f 小时", hours)
        else -> "${ms / 60_000} 分钟"
    }
}

// 歌词壁纸

@Composable
private fun LyricWallpaperPage(viewModel: CreativeToolsViewModel) {
    val stats by viewModel.statsSnapshot.collectAsStateWithLifecycle()
    val playback by viewModel.playbackState.collectAsStateWithLifecycle()
    val accentArgb = LocalYieYuTokens.current.accent.toArgb()

    // 选歌来源：正在播的 + 常听榜（都是真实数据，不摆假列表）
    val candidates = remember(stats, playback.currentSong) {
        val top = ListeningStatsLogic.topSongs(stats, limit = 10).map { it.song }
        val current = playback.currentSong
        (listOfNotNull(current) + top)
            .distinctBy { "${it.source.name}:${it.id}" }
            .filter { !it.isLocalFile() }
    }
    var selectedSong by remember { mutableStateOf<Song?>(null) }
    // 候选列表变化（切歌/榜单更新）时不抢用户已选的歌，只在没选时默认第一首
    LaunchedEffect(candidates) {
        selectedSong = selectedSong ?: candidates.firstOrNull()
    }
    var lyric by remember(selectedSong) { mutableStateOf<Lyric?>(null) }
    var lyricError by remember(selectedSong) { mutableStateOf<String?>(null) }
    var loadingLyric by remember(selectedSong) { mutableStateOf(false) }
    var startIndex by remember(selectedSong) { mutableIntStateOf(0) }
    var lineCount by rememberSaveable { mutableIntStateOf(4) }
    var targetIndex by rememberSaveable { mutableIntStateOf(0) }

    LaunchedEffect(selectedSong) {
        val song = selectedSong ?: return@LaunchedEffect
        loadingLyric = true
        lyricError = null
        viewModel.fetchLyric(song)
            .onSuccess { fetched ->
                lyric = fetched
                fetched.lines.none { it.text.isNotBlank() }
                    .takeIf { it }?.let {
                        lyricError = "这首歌没有可用歌词（平台没给或纯音乐），换一首试试"
                    }
            }
            .onFailure {
                lyric = null
                lyricError = "歌词拉取失败：${it.message ?: "网络或平台无响应"}"
            }
        loadingLyric = false
    }

    val lines = lyric?.lines ?: emptyList()
    val selectedLines = remember(lines, startIndex, lineCount) {
        LyricWallpaperPlan.selectLines(lines, startIndex, lineCount)
    }
    val bitmap by produceState<Bitmap?>(
        null, selectedSong, selectedLines, accentArgb,
    ) {
        value = selectedSong?.takeIf { selectedLines.isNotEmpty() }?.let {
            viewModel.renderWallpaperBitmap(it, selectedLines, accentArgb)
        }
    }

    LazyColumn(
        state = rememberRetainedLazyListState("creative:wallpaper"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { CreativeSectionTitle("选一首歌") }
        candidates.isEmpty().takeIf { it }?.let {
            item {
                CreativeCard {
                    Text(
                        "还没有可选的歌",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "先播一首歌，或听出常听榜单后，这里会出现可选歌曲。" +
                            "本地文件没有在线歌词，不列在这里。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        candidates.isNotEmpty().takeIf { it }?.let {
            items(candidates, key = { "${it.source.name}:${it.id}" }) { song ->
                val selected = song == selectedSong
                Surface(
                    onClick = { selectedSong = song },
                    shape = RoundedCornerShape(16.dp),
                    color = listOf(
                        MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.9f),
                    )[selected.asBit()],
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CoverImage(
                            model = song.coverUrl,
                            contentDescription = null,
                            modifier = Modifier.size(44.dp),
                            shape = RoundedCornerShape(10.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                song.title,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                song.artist,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        (song == playback.currentSong).takeIf { it }?.let {
                            Text(
                                "正在播",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }

        selectedSong?.let { selectedSong ->
            item { CreativeSectionTitle("选歌词行（点一行作为起点）") }
            when {
                loadingLyric -> item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "正在拉歌词…",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                lyricError != null -> item {
                    CreativeCard {
                        Text(
                            lyricError ?: "",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                else -> {
                    item {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "行数",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            (1..LyricWallpaperPlan.MAX_LINES).forEach { count ->
                                val selected = count == lineCount
                                Surface(
                                    onClick = { lineCount = count },
                                    shape = RoundedCornerShape(50),
                                    color = listOf(
                                        MaterialTheme.colorScheme.surface
                                            .copy(alpha = 0.84f),
                                        MaterialTheme.colorScheme.primary,
                                    )[selected.asBit()],
                                ) {
                                    Text(
                                        "$count",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = listOf(
                                            MaterialTheme.colorScheme.onSurface,
                                            MaterialTheme.colorScheme.onPrimary,
                                        )[selected.asBit()],
                                        modifier = Modifier.padding(
                                            horizontal = 11.dp, vertical = 7.dp,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    itemsIndexed(
                        lines,
                        key = { index, line -> "$index|${line.timeMs}" },
                    ) { index, line ->
                        line.text.takeUnless { it.isBlank() }
                            ?: return@itemsIndexed
                        val inSelection = line.text.trim() in selectedLines &&
                            index >= startIndex &&
                            index < startIndex + lineCount + 4
                        Text(
                            text = line.text,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = listOf(
                                FontWeight.Normal,
                                FontWeight.SemiBold,
                            )[(index == startIndex).asBit()],
                            // 行颜色表：0 普通 / 1 选中区间内 / 2 起点行
                            color = listOf(
                                MaterialTheme.colorScheme.onSurfaceVariant,
                                MaterialTheme.colorScheme.onSurface,
                                MaterialTheme.colorScheme.primary,
                            )[
                                (index == startIndex).asBit() * 2 +
                                    (index != startIndex && inSelection).asBit()
                            ],
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    listOf(
                                        Color.Transparent,
                                        MaterialTheme.colorScheme.primary
                                            .copy(alpha = 0.14f),
                                    )[(index == startIndex).asBit()],
                                )
                                .clickable { startIndex = index }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }

        selectedLines.isNotEmpty().takeIf { it }?.let {
            item { CreativeSectionTitle("预览") }
            item {
                val preview = bitmap
                Box(
                    Modifier.fillMaxWidth()
                        .heightIn(max = 520.dp)
                        .aspectRatio(9f / 16f)
                        .clip(RoundedCornerShape(18.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    preview?.let { shown ->
                        Image(
                            bitmap = shown.asImageBitmap(),
                            contentDescription = "歌词壁纸预览",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    (preview == null).takeIf { it }?.let {
                        CircularProgressIndicator()
                    }
                }
            }
            item {
                CapsuleSegmented(
                    options = listOf("桌面壁纸", "锁屏壁纸", "桌面+锁屏"),
                    selectedIndex = targetIndex,
                    onSelect = { targetIndex = it },
                )
            }
            item {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = {
                            bitmap?.let { bmp ->
                                val which = when (targetIndex) {
                                    1 -> WallpaperManager.FLAG_LOCK
                                    2 -> WallpaperManager.FLAG_SYSTEM or
                                        WallpaperManager.FLAG_LOCK
                                    else -> WallpaperManager.FLAG_SYSTEM
                                }
                                viewModel.setWallpaper(bmp, which)
                            }
                        },
                        enabled = bitmap != null,
                        modifier = Modifier.weight(1f),
                    ) { Text("设为壁纸") }
                    OutlinedButton(
                        onClick = {
                            bitmap?.let {
                                viewModel.saveImage(
                                    it,
                                    "YieYuMusic-歌词壁纸-${selectedSong?.title ?: ""}",
                                )
                            }
                        },
                        enabled = bitmap != null,
                        modifier = Modifier.weight(1f),
                    ) { Text("保存到相册") }
                    OutlinedButton(
                        onClick = {
                            bitmap?.let {
                                viewModel.shareImage(it, "YieYuMusic-歌词壁纸")
                            }
                        },
                        enabled = bitmap != null,
                        modifier = Modifier.weight(1f),
                    ) { Text("分享") }
                }
            }
            item {
                Text(
                    "壁纸尺寸按系统期望尺寸生成；部分厂商桌面会对壁纸再裁剪/滚动，" +
                        "歌词放在画面中央，裁剪也不容易切掉。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// 共用组件（音频子页也用）

@Composable
fun CreativeCard(content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) { content() }
    }
}

@Composable
fun CreativeSectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, top = 6.dp),
    )
}

/** 源文件选择：系统文件选择器 + 已下载列表。选中后回调带探测信息的源（探测在 IO 线程，
 * 失败 info 为 null 如实展示）。 */
@Composable
fun CreativeSourcePicker(
    viewModel: CreativeToolsViewModel,
    selected: CreativeSourceFile?,
    onSelected: (CreativeSourceFile) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var downloads by remember { mutableStateOf<List<CreativeSourceFile>>(emptyList()) }
    var showDownloads by rememberSaveable { mutableStateOf(false) }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        // 尽量拿持久读授权（标签写回还要写授权，拿不到时写回会如实失败）
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        val name = LocalSongReader.displayName(context, uri)
        scope.launch {
            onSelected(
                viewModel.probeSource(
                    CreativeSourceFile(uri, name, fromDownloads = false, info = null),
                ),
            )
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { filePicker.launch(arrayOf("audio/*")) },
                modifier = Modifier.weight(1f),
            ) { Text("选择本地文件") }
            OutlinedButton(
                onClick = {
                    showDownloads = !showDownloads
                    (showDownloads && downloads.isEmpty())
                        .takeIf { it }?.let {
                            scope.launch {
                                downloads = viewModel.downloadedSources()
                            }
                        }
                },
                modifier = Modifier.weight(1f),
            ) {
                Text(listOf("从已下载选", "收起已下载")[showDownloads.asBit()])
            }
        }
        showDownloads.takeIf { it }?.let {
            downloads.isEmpty().takeIf { it }?.let {
                Text(
                    "没有已下载完成且文件还在的歌曲（先到下载页下几首，或选本地文件）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            downloads.isNotEmpty().takeIf { it }?.let {
                downloads.take(30).forEach { source ->
                    val isSelected = selected?.uri == source.uri
                    Surface(
                        onClick = {
                            scope.launch { onSelected(viewModel.probeSource(source)) }
                        },
                        shape = RoundedCornerShape(14.dp),
                        color = listOf(
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.9f),
                        )[isSelected.asBit()],
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            source.displayName,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(
                                horizontal = 14.dp, vertical = 11.dp,
                            ),
                        )
                    }
                }
                (downloads.size > 30).takeIf { it }?.let {
                    Text(
                        "只显示前 30 首已下载，其余请用文件选择器选",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        selected?.let { source ->
            CreativeCard {
                Text(
                    source.displayName,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                val info = source.info
                Text(
                    info?.let { shown ->
                        // 源信息段落表：读不到的字段不入表
                        listOfNotNull(
                            "时长 ${formatClock(shown.durationMs)}",
                            shown.sampleRate.takeIf { it > 0 }
                                ?.let { " · ${it}Hz" },
                            shown.channels.takeIf { it > 0 }
                                ?.let { " · $it 声道" },
                            " · ${shown.mime}",
                            " · 已下载".takeIf { source.fromDownloads },
                        ).joinToString("")
                    } ?: "读不出这个文件的音频信息（可能不是音频或已损坏），" +
                        "继续处理大概率会失败",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

fun formatClock(ms: Long): String = ms.takeIf { it > 0L }?.let { formatClockPositive(it) } ?: "未知"

private fun formatClockPositive(ms: Long): String {
    val totalSeconds = ms / 1000L
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return ("${minutes / 60}:${(minutes % 60).toString().padStart(2, '0')}:" +
        seconds.toString().padStart(2, '0'))
        .takeIf { minutes >= 60 }
        ?: "$minutes:${seconds.toString().padStart(2, '0')}"
}
