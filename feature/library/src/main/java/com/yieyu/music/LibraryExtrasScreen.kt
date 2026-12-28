package com.yieyu.music

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.DayPlayStat
import com.yieyu.core.domain.model.ListeningStatsLogic
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.BackupImportStrategy
import com.yieyu.core.domain.repository.BackupPreview
import com.yieyu.core.domain.repository.BackupRepository
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.util.HttpDefaults
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.ui.CapsuleRadio
import com.yieyu.core.ui.rememberRetainedLazyListState
import com.yieyu.core.ui.CapsuleSegmented
import com.yieyu.core.ui.CoverImage
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yieyu.core.ui.identityKey
import com.yieyu.core.ui.SimpleTopBar
import com.yieyu.core.ui.SongLine
import com.yieyu.core.ui.SectionLabel
import com.yieyu.core.domain.util.readBytesCapped

/** 资料库扩展页：听歌统计 / 智能歌单 / 歌单导入 / 备份恢复。入口在资料库页（[
 * LibraryToolsSection]），子页在资料库 Tab 内切换，不占底部导航、也不进设置页。 */

enum class LibraryExtraPage(val title: String) {
    STATS("听歌统计"),
    SMART("智能歌单"),
    IMPORT("导入歌单"),
    BACKUP("备份与恢复"),
    PLAYGROUND("玩法"),
    CREATIVE("创作工具"),
    PODCAST("播客 / 有声书"),
    RECORDER("高清录音"),
    PRO_TOOLS("专业工具"),
    VISUALS("资料库可视化"),
    DISCOVERY("发现与歌单智能"),
}

@Composable
fun LibraryToolsSection(onOpen: (LibraryExtraPage) -> Unit) {
    Column {
        Text(
            text = "资料库工具",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 2.dp),
        )
        LazyRow(
            state = rememberRetainedLazyListState("library:tools", itemCount = 11),
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                ToolCard(
                    Icons.Filled.Search,
                    "发现与智能",
                    "歌词搜歌 / 失效替换 / 配速 / 胶囊 / 识曲 / 续播",
                ) {
                    onOpen(LibraryExtraPage.DISCOVERY)
                }
            }
            item {
                ToolCard(
                    Icons.Filled.GridView,
                    "资料库可视化",
                    "封面墙 / 时间线 / 关系图 / 心情日历",
                ) {
                    onOpen(LibraryExtraPage.VISUALS)
                }
            }
            item {
                ToolCard(Icons.Filled.BarChart, "听歌统计", "时长 / 次数 / 周视图") {
                    onOpen(LibraryExtraPage.STATS)
                }
            }
            item {
                ToolCard(Icons.Filled.Shuffle, "智能歌单", "常听 / 漫游 / 平台") {
                    onOpen(LibraryExtraPage.SMART)
                }
            }
            item {
                ToolCard(Icons.Filled.PlaylistAdd, "导入歌单", "链接 / 分享码 / LX 文件") {
                    onOpen(LibraryExtraPage.IMPORT)
                }
            }
            item {
                ToolCard(Icons.Filled.Backup, "备份恢复", "本 App / LX 备份文件") {
                    onOpen(LibraryExtraPage.BACKUP)
                }
            }
            item {
                ToolCard(
                    Icons.Filled.Radio,
                    "玩法",
                    "情绪电台 / 时光机 / 双耳 / 日记 / 蓝牙场景",
                ) {
                    onOpen(LibraryExtraPage.PLAYGROUND)
                }
            }
            item {
                ToolCard(
                    Icons.Filled.AutoAwesome,
                    "创作工具",
                    "年度报告 / 铃声 / 标签 / 歌词壁纸 / 转码",
                ) {
                    onOpen(LibraryExtraPage.CREATIVE)
                }
            }
            item {
                ToolCard(
                    Icons.Filled.Podcasts,
                    "播客 / 有声书",
                    "继续听 / 跳静音 / 书签章节",
                ) {
                    onOpen(LibraryExtraPage.PODCAST)
                }
            }
            item {
                ToolCard(
                    Icons.Filled.Mic,
                    "高清录音",
                    "WAV / FLAC 无损 / 电平表",
                ) {
                    onOpen(LibraryExtraPage.RECORDER)
                }
            }
            item {
                ToolCard(
                    Icons.Filled.Analytics,
                    "专业工具",
                    "情绪曲线 / DJ 双碟 / 调音器 / 分析仪",
                ) {
                    onOpen(LibraryExtraPage.PRO_TOOLS)
                }
            }
        }
    }
}

@Composable
private fun ToolCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
    ) {
        Column(
            modifier = Modifier.size(width = 104.dp, height = 116.dp).padding(10.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(26.dp),
            )
            Spacer(Modifier.height(8.dp))
            Text(title, style = MaterialTheme.typography.labelMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
        }
    }
}


/** 外部功能页插槽：工具/发现屋页面由 app 组装注入，资料库屋不认识别的 feature（R3） */
class LibraryExternalPages(
    val playground: @Composable ((String) -> Unit, (Song) -> Unit, (Song) -> Unit) -> Unit =
        { _, _, _ -> },
    val creative: @Composable ((String) -> Unit) -> Unit = {},
    val proTools: @Composable ((String) -> Unit) -> Unit = {},
    val recorder: @Composable () -> Unit = {},
    val discoverySmart: @Composable ((String) -> Unit, (Song) -> Unit, (Song) -> Unit) -> Unit =
        { _, _, _ -> },
)

@Composable
fun LibraryExtraHost(
    page: LibraryExtraPage,
    viewModel: LibraryExtrasViewModel,
    onClose: () -> Unit,
    onMessage: (String) -> Unit,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
    /** 系统分享（ACTION_SEND）带进来的文本，进导入页预填 */
    sharedImportText: String? = null,
    /** 封面墙点歌单砖进歌单详情 */
    onOpenPlaylist: (String) -> Unit = {},
    /** 关系图点节点进歌手页：(平台 apiValue, 歌手 id, 歌手名) */
    onOpenArtistByRef: (String, String?, String) -> Unit = { _, _, _ -> },
    externalPages: LibraryExternalPages = LibraryExternalPages(),
) {
    BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize()) {
        SimpleTopBar(title = page.title, onBack = onClose)
        when (page) {
            LibraryExtraPage.STATS -> StatsPage(viewModel, onOpenArtist, onOpenAlbum)
            LibraryExtraPage.SMART -> SmartPage(viewModel, onOpenArtist, onOpenAlbum)
            LibraryExtraPage.IMPORT -> ImportPage(viewModel, onMessage, sharedImportText)
            LibraryExtraPage.BACKUP -> BackupPage(viewModel, onMessage)
            LibraryExtraPage.PLAYGROUND -> externalPages.playground(onMessage, onOpenArtist, onOpenAlbum)
            LibraryExtraPage.CREATIVE -> externalPages.creative(onMessage)
            LibraryExtraPage.PRO_TOOLS -> externalPages.proTools(onMessage)
            LibraryExtraPage.PODCAST -> PodcastLibraryPage(onMessage = onMessage)
            LibraryExtraPage.RECORDER -> externalPages.recorder()
            LibraryExtraPage.DISCOVERY -> externalPages.discoverySmart(onMessage, onOpenArtist, onOpenAlbum)
            LibraryExtraPage.VISUALS -> LibraryVisualsHost(
                viewModel = viewModel,
                onOpenPlaylist = onOpenPlaylist,
                onOpenArtistByRef = onOpenArtistByRef,
            )
        }
    }
}

// 听歌统计

@Composable
private fun StatsPage(
    viewModel: LibraryExtrasViewModel,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
) {
    val stats by viewModel.statsSnapshot.collectAsStateWithLifecycle()
    val nowPlaying = rememberNowPlaying(viewModel.playbackState)
    var showClearDialog by rememberSaveable { mutableStateOf(false) }

    val dayStarts = remember { lastSevenDayStarts() }
    val week = remember(stats, dayStarts) {
        ListeningStatsLogic.weekSeries(stats, dayStarts)
    }
    val topSongs = remember(stats) { ListeningStatsLogic.topSongs(stats) }
    val topArtists = remember(stats) { ListeningStatsLogic.topArtists(stats) }

    LazyColumn(
        state = rememberRetainedLazyListState("library:stats"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        "累计听了 ${formatListened(stats.totalListenedMs)} · " +
                            "有效播放 ${stats.totalPlayCount} 次",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "有效播放 = 一首歌连续听满 30 秒，或听满整曲一半（至少 10 秒）。" +
                            "统计只存在本机，不上传。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    WeekBars(week)
                }
            }
        }

        stats.songs.isEmpty().takeIf { it }?.let {
            item {
                Text(
                    "还没有统计数据，听满一首歌（或 30 秒）后这里就有记录了。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
            }
        }

        topArtists.isNotEmpty().takeIf { it }?.let {
            item { SectionLabel("最常听的歌手") }
            itemsIndexed(topArtists, key = { index, artist -> "${artist.artist}#$index" }) { index, artist ->
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${index + 1}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(28.dp),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            artist.artist,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${artist.songCount} 首歌 · ${formatListened(artist.listenedMs)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        "${artist.playCount} 次",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        topSongs.isNotEmpty().takeIf { it }?.let {
            item { SectionLabel("最常听的歌") }
            val songs = topSongs.map { it.song }
            itemsIndexed(
                topSongs,
                key = { index, stat -> "${stat.song.identityKey()}#$index" },
            ) { _, stat ->
                SongLine(
                    song = stat.song,
                    highlighted = nowPlaying.highlighted(stat.song),
                    buffering = nowPlaying.buffering(stat.song),
                    onClick = { viewModel.playFrom(songs, stat.song) },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    onOpenArtist = onOpenArtist,
                    onOpenAlbum = onOpenAlbum,
                    trailing = {
                        Text(
                            "${stat.playCount} 次",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                )
            }
        }

        stats.songs.isNotEmpty().takeIf { it }?.let {
            item {
                OutlinedButton(
                    onClick = { showClearDialog = true },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("清空统计")
                }
            }
        }
    }

    showClearDialog.takeIf { it }?.let {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("清空听歌统计？") },
            text = { Text("累计时长、次数和周视图都会清零，收藏和歌单不受影响。此操作不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    showClearDialog = false
                    viewModel.clearStats()
                }) { Text("清空") }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun WeekBars(week: List<DayPlayStat>) {
    val maxMs = week.maxOfOrNull { it.listenedMs }?.coerceAtLeast(1L) ?: 1L
    val weekday = SimpleDateFormat("E", Locale.CHINA)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Bottom,
    ) {
        week.forEach { day ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    day.listenedMs.takeIf { it > 0 }
                        ?.let { formatMinutes(it) } ?: "0",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                Box(
                    modifier = Modifier
                        .width(22.dp)
                        .height((8f + 72f * day.listenedMs / maxMs).dp)
                        .background(
                            color = listOf(
                                MaterialTheme.colorScheme.onSurfaceVariant
                                    .copy(alpha = 0.25f),
                                MaterialTheme.colorScheme.primary,
                            )[(day.listenedMs > 0).asBit()],
                            shape = RoundedCornerShape(6.dp),
                        ),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    weekday.format(Date(day.dayStartMs)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    Text(
        "近 7 天收听时长（分钟）",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 6.dp),
    )
}

// 智能歌单

private data class SmartList(val title: String, val songs: List<Song>)

@Composable
private fun SmartPage(
    viewModel: LibraryExtrasViewModel,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
) {
    val library by viewModel.librarySnapshot.collectAsStateWithLifecycle()
    val stats by viewModel.statsSnapshot.collectAsStateWithLifecycle()
    val nowPlaying = rememberNowPlaying(viewModel.playbackState)
    var openList by remember { mutableStateOf<SmartList?>(null) }
    var roamSeed by rememberSaveable { mutableStateOf(0) }

    // 资料库/统计变化时重算；随机漫游只在点「换一批」时重抽
    val recentMost = remember(library, stats) { viewModel.recentlyMostPlayed() }
    val roam = remember(library, roamSeed) { viewModel.randomRoam() }
    val platformCounts = remember(library) { viewModel.platformCounts() }

    val current = openList
    current?.let { current ->
        BackHandler { openList = null }
        Column(Modifier.fillMaxSize()) {
            SimpleTopBar(title = current.title, onBack = { openList = null }) {
                current.songs.isNotEmpty().takeIf { it }?.let {
                    TextButton(onClick = { viewModel.playAll(current.songs) }) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null)
                        Text("播放全部")
                    }
                }
            }
            current.songs.isEmpty().takeIf { it }?.let {
                Text(
                    "这里还没有歌。先收藏几首或建个歌单，再回来看看。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                )
            }
            current.songs.isNotEmpty().takeIf { it }?.let {
                LazyColumn(
                    state = rememberRetainedLazyListState(
                        "library:smart:${current.title}",
                        itemCount = current.songs.size,
                    ),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    itemsIndexed(
                        current.songs,
                        key = { index, song -> "${song.identityKey()}#$index" },
                    ) { _, song ->
                        SongLine(
                            song = song,
                            highlighted = nowPlaying.highlighted(song),
                            buffering = nowPlaying.buffering(song),
                            onClick = { viewModel.playFrom(current.songs, song) },
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            onOpenArtist = onOpenArtist,
                            onOpenAlbum = onOpenAlbum,
                        )
                    }
                }
            }
        }
        return
    }

    LazyColumn(
        state = rememberRetainedLazyListState("library:smart"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item {
            SmartCard(
                title = "最近常听",
                subtitle = listOf(
                    "还没有统计，先按最近播放排 · ${recentMost.size} 首",
                    "按近 30 天有效播放次数排 · ${recentMost.size} 首",
                )[stats.songs.any { it.playCount > 0 }.asBit()],
                songs = recentMost,
                onOpen = { openList = SmartList("最近常听", recentMost) },
                onPlayAll = { viewModel.playAll(recentMost) },
            )
        }
        item {
            SmartCard(
                title = "随机漫游",
                subtitle = "从收藏 + 歌单 + 最近里随机抽 · ${roam.size} 首",
                songs = roam,
                onOpen = { openList = SmartList("随机漫游", roam) },
                onPlayAll = { viewModel.playAll(roam) },
                trailing = {
                    IconButton(onClick = { roamSeed++ }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "换一批")
                    }
                },
            )
        }
        item { SectionLabel("按平台筛选（收藏 + 歌单）") }
        platformCounts.isEmpty().takeIf { it }?.let {
            item {
                Text(
                    "收藏和歌单里还没有歌，没有可筛选的平台。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
            }
        }
        items(platformCounts.entries.toList(), key = { it.key.name }) { (platform, count) ->
            val songs = remember(library, platform) { viewModel.byPlatform(platform) }
            SmartCard(
                title = platform.label,
                subtitle = "$count 首 · ${platform.capabilityNote}",
                songs = songs,
                onOpen = { openList = SmartList(platform.label, songs) },
                onPlayAll = { viewModel.playAll(songs) },
            )
        }
    }
}

@Composable
private fun SmartCard(
    title: String,
    subtitle: String,
    songs: List<Song>,
    onOpen: () -> Unit,
    onPlayAll: () -> Unit,
    trailing: @Composable (() -> Unit)? = null,
) {
    Surface(
        onClick = onOpen,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoverImage(
                model = songs.firstOrNull()?.coverUrl,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                shape = RoundedCornerShape(10.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                )
            }
            trailing?.invoke()
            IconButton(onClick = onPlayAll, enabled = songs.isNotEmpty()) {
                Icon(Icons.Filled.PlayArrow, contentDescription = "播放全部")
            }
        }
    }
}

// 歌单导入

@Composable
private fun ImportPage(
    viewModel: LibraryExtrasViewModel,
    onMessage: (String) -> Unit,
    sharedImportText: String? = null,
) {
    val state by viewModel.importState.collectAsStateWithLifecycle()
    var text by rememberSaveable { mutableStateOf("") }
    // 系统分享带进来的文本预填（新分享覆盖旧输入，只填不自动拉取，
    // 拉不拉由用户点按钮确认）
    androidx.compose.runtime.LaunchedEffect(sharedImportText) {
        sharedImportText?.takeIf { it.isNotBlank() }?.let { text = it }
    }
    var barePlatformName by rememberSaveable { mutableStateOf(MusicPlatform.NETEASE.name) }
    val importContext = LocalContext.current
    val importScope = rememberCoroutineScope()
    var decodingQr by remember { mutableStateOf(false) }
    // 选二维码图片识码：本地 ZXing 解码（无相机权限需求），
    // 解出的文本填回输入框并直接拉预览
    val qrImagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        decodingQr = true
        importScope.launch {
            val decoded = withContext(Dispatchers.IO) {
                runCatching { decodeQrImage(importContext, uri) }.getOrNull()
            }
            decodingQr = false
            decoded.isNullOrBlank().takeIf { it }?.let {
                onMessage("这张图里没识别出二维码，换一张清晰的试试")
            }
            decoded?.takeIf { it.isNotBlank() }?.let { shown ->
                text = shown
                viewModel.fetchImport(
                    shown,
                    MusicPlatform.entries.firstOrNull { it.name == barePlatformName }
                        ?: MusicPlatform.NETEASE,
                )
            }
        }
    }
    val barePlatform = MusicPlatform.entries.firstOrNull { it.name == barePlatformName }
        ?: MusicPlatform.NETEASE

    LazyColumn(
        state = rememberRetainedLazyListState("library:import"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        item {
            // 小板块一：分享单曲
            Text(
                "分享单曲",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "粘贴番茄音乐的分享文案或链接（也可以在番茄里点分享、选本 App），" +
                    "解析出歌名/歌手后预览。番茄无直连播放，点播时自动匹配" +
                    "其他平台同名同歌手版本，实际来源会如实标注。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            // 小板块二：歌单链接
            Text(
                "歌单链接",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "粘贴网易云 / QQ / 酷狗 / 酷我歌单或哔哩收藏夹链接（或纯数字歌单 ID），" +
                    "拉取后预览确认，再存成本地歌单。匿名接口，不需要登录；" +
                    "私密歌单拿不到。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            // 小板块三：夜雨音乐分享码 / 二维码
            Text(
                "分享码 / 二维码",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "粘贴夜雨音乐的歌单分享码（YIEYU-PL1 开头），或选一张歌单二维码图片识别。" +
                    "歌曲保留各自平台引用，原平台播不了时自动换源并标注实际来源。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { qrImagePicker.launch("image/*") },
                enabled = !decodingQr,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    listOf("选二维码图片导入", "识别中…")[decodingQr.asBit()],
                )
            }
            Spacer(Modifier.height(12.dp))
            // 小板块四：LX Music 歌单/备份文件
            LxImportSection(viewModel, onMessage, showPasteHint = true)
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("分享文案 / 链接 / 歌单 ID / 分享码 / LX JSON") },
                placeholder = { Text("【音乐《歌名》—歌手】… 或歌单链接") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
                maxLines = 4,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "纯数字 ID 属于哪个平台：",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            CapsuleSegmented(
                options = listOf("网易云", "QQ音乐"),
                selectedIndex = (barePlatform == MusicPlatform.QQ).asBit(),
                onSelect = {
                    barePlatformName = listOf(
                        MusicPlatform.NETEASE.name,
                        MusicPlatform.QQ.name,
                    )[(it == 1).asBit()]
                },
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { viewModel.fetchImport(text, barePlatform) },
                enabled = text.isNotBlank() && state != PlaylistImportUiState.Loading,
                modifier = Modifier.fillMaxWidth(),
            ) {
                (state == PlaylistImportUiState.Loading).takeIf { it }?.let {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("拉取中…")
                }
                (state != PlaylistImportUiState.Loading).takeIf { it }?.let {
                    Text("拉取预览")
                }
            }
        }

        when (val current = state) {
            is PlaylistImportUiState.Failed -> item {
                Spacer(Modifier.height(12.dp))
                Text(
                    current.reason,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            is PlaylistImportUiState.Preview -> item {
                val imported = current.imported
                Spacer(Modifier.height(16.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CoverImage(
                                model = imported.coverUrl
                                    ?: imported.songs.firstOrNull()?.coverUrl,
                                contentDescription = null,
                                modifier = Modifier.size(56.dp),
                                shape = RoundedCornerShape(10.dp),
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    imported.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    listOfNotNull(
                                        imported.platform.label,
                                        imported.creator?.let { " · $it" },
                                        " · ${imported.songs.size} 首",
                                        " / 平台报 ${imported.declaredTrackCount} 首"
                                            .takeIf {
                                                imported.declaredTrackCount >
                                                    imported.songs.size
                                            },
                                    ).joinToString(""),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        (imported.missingCount > 0).takeIf { it }?.let {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "有 ${imported.missingCount} 首没拿到（可能已下架或超过导入上限），" +
                                    "导入的是其余 ${imported.songs.size} 首。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        imported.note?.let { note ->
                            Spacer(Modifier.height(8.dp))
                            Text(
                                note,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        imported.songs.take(5).forEach { song ->
                            Text(
                                "· ${song.title} — ${song.artist}",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        (imported.songs.size > 5).takeIf { it }?.let {
                            Text(
                                "… 等 ${imported.songs.size} 首",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(14.dp))
                        imported.isSingleSong.takeIf { it }?.let {
                            // 分享单曲：直接播（自动换源）/ 收藏 / 建歌单，三选一
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = { viewModel.playPreview() },
                                    modifier = Modifier.weight(1f),
                                ) { Text("播放") }
                                OutlinedButton(
                                    onClick = {
                                        viewModel.favoritePreview()?.let(onMessage)
                                    },
                                    modifier = Modifier.weight(1f),
                                ) { Text("收藏") }
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        viewModel.confirmImport()?.let(onMessage)
                                    },
                                    modifier = Modifier.weight(1f),
                                ) { Text("导入为本地歌单") }
                                OutlinedButton(onClick = { viewModel.resetImport() }) {
                                    Text("取消")
                                }
                            }
                        }
                        imported.isSingleSong.takeUnless { it }?.let {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = {
                                        viewModel.confirmImport()?.let(onMessage)
                                    },
                                    modifier = Modifier.weight(1f),
                                ) { Text("导入为本地歌单") }
                                OutlinedButton(onClick = { viewModel.resetImport() }) {
                                    Text("取消")
                                }
                            }
                        }
                    }
                }
            }

            else -> Unit
        }
    }
}

// 备份与恢复

@Composable
private fun BackupPage(
    viewModel: LibraryExtrasViewModel,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<BackupPreview?>(null) }
    var strategy by rememberSaveable { mutableStateOf(BackupImportStrategy.MERGE.name) }
    var busy by remember { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(HttpDefaults.MIME_APPLICATION_JSON),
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
            onMessage(
                listOf(
                    "导出失败：${result.exceptionOrNull()?.message}",
                    "备份已导出",
                )[result.isSuccess.asBit()],
            )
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
                .onFailure { onMessage(it.message ?: "导入失败") }
        }
    }

    LazyColumn(
        state = rememberRetainedLazyListState("library:backup"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        item {
            Text(
                "把收藏、歌单、最近播放、播放/音效设置与预设（含头追踪/个人HRTF/动态范围扩展/房间EQ与档案/IR来源）、" +
                    "主题与字体选择、问候昵称、界面与桌面歌词（含版式/对齐/第二行）、" +
                    "番茄专注设置与记录、流量历史聚合、敲击切歌与空间声场、智能缓存/音乐闹钟/歌词校准设置导出为单个文件；" +
                    "导入的 IR 文件会内嵌（单个≤4MB、总量≤8MB，超限跳过并在预览明示）；" +
                    "导入时先预览内容，再选合并或覆盖。文件带格式版本与校验和，损坏会被拒绝。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "不会导出：解析服务地址与密钥、cookie/登录态、主题背景图文件、" +
                    "歌单自定义封面图、下载任务、播放队列、听歌统计。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.CHINA).format(Date())
                    exportLauncher.launch("yieyu-backup-$stamp.json")
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("导出备份文件") }
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = { importLauncher.launch(arrayOf("*/*")) },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("从备份文件导入") }
            busy.takeIf { it }?.let {
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("处理中…", style = MaterialTheme.typography.bodySmall)
                }
            }
            Spacer(Modifier.height(20.dp))
            LxImportSection(viewModel, onMessage)
        }
    }

    val currentPreview = preview
    currentPreview?.let { currentPreview ->
        AlertDialog(
            onDismissRequest = {
                preview = null
                viewModel.discardBackup()
            },
            title = { Text("导入备份？") },
            text = {
                Column {
                    Text(
                        // 预览段落表：每行一段，没有的段落不入表；
                        // 行尾换行与原 appendLine 口径一致，末行视频壁纸不带换行
                        listOfNotNull(
                            "导出于 " + SimpleDateFormat(
                                "yyyy-MM-dd HH:mm", Locale.CHINA,
                            ).format(Date(currentPreview.exportedAtMs)),
                            "收藏 ${currentPreview.favoriteCount} 首",
                            "歌单 ${currentPreview.playlistCount} 个" +
                                "（共 ${currentPreview.playlistSongCount} 首）",
                            "最近播放 ${currentPreview.recentCount} 条",
                            "均衡预设 ${currentPreview.eqPresetCount} 组",
                            "搜索历史 ${currentPreview.searchHistoryCount} 条",
                            "主题参数 " +
                                listOf("无", "有")[currentPreview.hasTheme.asBit()] +
                                " · 播放设置 " + listOf("无", "有")[
                                    currentPreview.hasPlaybackSettings.asBit()
                                ] +
                                " · 界面/桌面歌词设置 " + listOf("无", "有")[
                                    currentPreview.hasExtraSettings.asBit()
                                ],
                            currentPreview.desktopLyricStyleLabel?.let { label ->
                                "桌面歌词版式 $label（含对齐/第二行设置）"
                            },
                            ("番茄专注记录 ${currentPreview.focusRecordCount} 条" +
                                "（含专注设置）").takeIf {
                                    currentPreview.focusRecordCount > 0
                                },
                            "流量历史聚合 有（覆盖恢复时整体替换）".takeIf {
                                currentPreview.hasDataUsageHistory
                            },
                            "敲击切歌/空间声场设置 有".takeIf {
                                currentPreview.hasSensorSettings
                            },
                            "高级音效（头追踪/个人HRTF/动态范围扩展/" +
                                "房间EQ/IR来源） 有".takeIf {
                                    currentPreview.hasAdvancedAudioSettings
                                } ?: "高级音效 备份里没有（旧备份），覆盖恢复保留本机这组设置"
                                .takeIf {
                                    currentPreview.hasPlaybackSettings
                                },
                            "房间声学档案 ${currentPreview.roomProfileCount} 个"
                                .takeIf { currentPreview.roomProfileCount > 0 },
                            ("导入 IR 文件 ${currentPreview.importedIrCount} 个" +
                                "（已内嵌，恢复按原样写回）").takeIf {
                                    currentPreview.importedIrCount > 0
                                },
                            ("另有 ${currentPreview.importedIrSkippedCount} 个" +
                                "导入 IR 超过备份上限，未随备份走").takeIf {
                                    currentPreview.importedIrSkippedCount > 0
                                },
                            "智能缓存/音乐闹钟/歌词校准/录音格式设置 有".takeIf {
                                currentPreview.hasSmartAlarmSettings
                            },
                            ("已下载字体记录 ${currentPreview.downloadedFontCount} 款" +
                                "（文件不随备份走，恢复后需重新下载）").takeIf {
                                    currentPreview.downloadedFontCount > 0
                                },
                        ).joinToString("\n", postfix = "\n") +
                            "备份时用了视频壁纸（文件不随备份走，恢复保留本机壁纸）"
                                .takeIf { currentPreview.hasVideoWallpaper }
                                .orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(12.dp))
                    StrategyRow(
                        selected = strategy == BackupImportStrategy.MERGE.name,
                        title = "合并（推荐）",
                        subtitle = "收藏/歌单/最近取并集，同名歌单合并曲目；本机设置与主题不变",
                        onClick = { strategy = BackupImportStrategy.MERGE.name },
                    )
                    StrategyRow(
                        selected = strategy == BackupImportStrategy.OVERWRITE.name,
                        title = "覆盖",
                        subtitle = "资料库整体替换为备份内容，设置/主题/预设/字体选择也一并恢复（背景图与视频壁纸保留本机的）",
                        onClick = { strategy = BackupImportStrategy.OVERWRITE.name },
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val chosen = BackupImportStrategy.entries
                        .firstOrNull { it.name == strategy } ?: BackupImportStrategy.MERGE
                    preview = null
                    viewModel.applyBackup(chosen)
                        .onSuccess {
                            onMessage(
                                listOf(
                                    "已覆盖恢复备份",
                                    "已合并导入备份",
                                )[(chosen == BackupImportStrategy.MERGE).asBit()],
                            )
                        }
                        .onFailure { onMessage(it.message ?: "导入失败") }
                }) { Text("确认导入") }
            },
            dismissButton = {
                TextButton(onClick = {
                    preview = null
                    viewModel.discardBackup()
                }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun StrategyRow(
    selected: Boolean,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Surface(onClick = onClick, color = Color.Transparent) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CapsuleRadio(selected = selected)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// 小工具

/** 近 7 天的本地 00:00（从旧到新），按日历推算避开夏令时 23/25 小时日 */
private fun lastSevenDayStarts(nowMs: Long = System.currentTimeMillis()): List<Long> {
    val calendar = Calendar.getInstance()
    calendar.timeInMillis = nowMs
    calendar.set(Calendar.HOUR_OF_DAY, 0)
    calendar.set(Calendar.MINUTE, 0)
    calendar.set(Calendar.SECOND, 0)
    calendar.set(Calendar.MILLISECOND, 0)
    return (6 downTo 0).map { daysAgo ->
        val copy = calendar.clone() as Calendar
        copy.add(Calendar.DAY_OF_YEAR, -daysAgo)
        copy.timeInMillis
    }
}

private fun formatListened(ms: Long): String {
    val minutes = ms / 60_000L
    return when {
        minutes < 1 -> "不到 1 分钟"
        minutes < 60 -> "$minutes 分钟"
        else -> "${minutes / 60} 小时 ${minutes % 60} 分"
    }
}

private fun formatMinutes(ms: Long): String {
    val minutes = ms / 60_000L
    return "<1".takeIf { minutes < 1 && ms > 0 } ?: minutes.toString()
}
