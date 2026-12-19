package com.yieyu.music

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items as staggeredItems
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.request.ImageRequest
import com.yieyu.core.domain.util.ArtistRelationGraph
import com.yieyu.core.domain.util.CoverWall
import com.yieyu.core.domain.util.MoodCalendar
import com.yieyu.core.domain.util.TimelineReplay
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.rememberRetainedLazyListState
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.highlightClickable
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** 资料库可视化大板块：封面墙 / 时间线回放 / 歌手关系图 / 心情日历。大板块点进小板块（本页内切换），
 * 数据全部来自本机真实记录：收藏、歌单、最近播放、听歌统计、听歌日记。没有数据就如实空态。 */

private enum class VisualPage(val title: String, val subtitle: String) {
    COVER_WALL("封面墙", "收藏与歌单的封面瀑布墙"),
    TIMELINE("听歌时间线", "拖动时间，看看那时在听什么"),
    RELATIONS("歌手关系图", "合作与同专辑的真实关系"),
    MOOD_CALENDAR("心情日历", "日记里的心情，按天排好"),
}

@Composable
internal fun LibraryVisualsHost(
    viewModel: LibraryExtrasViewModel,
    onOpenPlaylist: (String) -> Unit,
    onOpenArtistByRef: (String, String?, String) -> Unit,
) {
    var pageName by rememberSaveable { mutableStateOf<String?>(null) }
    val page = VisualPage.entries.firstOrNull { it.name == pageName }
    // 系统返回先回可视化列表；不接的话外层 LibraryExtraHost 的
    // BackHandler 会直接把整个工具页关掉，跳过这一层
    BackHandler(enabled = page != null) { pageName = null }
    if (page == null) {
        VisualIndexPage(viewModel) { pageName = it.name }
        return
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { pageName = null }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回可视化列表")
            }
            Text(
                text = page.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
            )
        }
        when (page) {
            VisualPage.COVER_WALL -> CoverWallPage(viewModel, onOpenPlaylist)
            VisualPage.TIMELINE -> TimelinePage(viewModel)
            VisualPage.RELATIONS -> RelationsPage(viewModel, onOpenArtistByRef)
            VisualPage.MOOD_CALENDAR -> MoodCalendarPage(viewModel)
        }
    }
}

@Composable
private fun VisualIndexPage(
    viewModel: LibraryExtrasViewModel,
    onOpen: (VisualPage) -> Unit,
) {
    val library by viewModel.librarySnapshot.collectAsStateWithLifecycle()
    val diary by viewModel.diaryEntries.collectAsStateWithLifecycle()
    val counts = mapOf(
        VisualPage.COVER_WALL to
            "${library.playlists.size} 个歌单 · ${library.favorites.size} 首收藏",
        VisualPage.TIMELINE to "${library.recents.size} 条最近播放",
        VisualPage.RELATIONS to "从收藏、歌单与最近播放派生",
        VisualPage.MOOD_CALENDAR to "${diary.size} 天日记",
    )
    LazyColumn(
        state = rememberRetainedLazyListState("library:visuals:index"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(VisualPage.entries, key = { it.name }) { page ->
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                modifier = Modifier.fillMaxWidth()
                    .highlightClickable(shape = RoundedCornerShape(18.dp)) { onOpen(page) },
            ) {
                Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
                    Text(
                        text = page.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = page.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = counts[page].orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }
        item {
            Text(
                text = "这些画面只用你本机的收藏、播放与日记记录，不上传、不编造。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun VisualEmptyHint(text: String) {
    Box(Modifier.fillMaxSize().padding(horizontal = 32.dp), Alignment.Center) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

// ------------------------------------------------------------------ 封面墙

@Composable
private fun CoverWallPage(
    viewModel: LibraryExtrasViewModel,
    onOpenPlaylist: (String) -> Unit,
) {
    val library by viewModel.librarySnapshot.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf<CoverWall.Kind?>(null) }
    val tiles = remember(library) { CoverWall.tiles(library) }
    val shown = remember(tiles, filter) {
        filter?.let { kind -> tiles.filter { it.kind == kind } } ?: tiles
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CapsuleChip(selected = filter == null, onClick = { filter = null }) {
                Text("全部")
            }
            CapsuleChip(
                selected = filter == CoverWall.Kind.PLAYLIST,
                onClick = { filter = CoverWall.Kind.PLAYLIST },
            ) { Text("歌单") }
            CapsuleChip(
                selected = filter == CoverWall.Kind.FAVORITE,
                onClick = { filter = CoverWall.Kind.FAVORITE },
            ) { Text("收藏") }
        }
        shown.isEmpty().takeIf { it }?.let {
            VisualEmptyHint(
                when (filter) {
                    CoverWall.Kind.PLAYLIST -> "还没有歌单。建一个歌单，这里就有了第一块砖。"
                    CoverWall.Kind.FAVORITE -> "还没有收藏。播放页点一下红心，封面会贴到这面墙上。"
                    null -> "墙还空着。收藏几首歌或建个歌单，封面会慢慢贴满。"
                },
            )
        }
        shown.isNotEmpty().takeIf { it }?.let {
            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Adaptive(112.dp),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalItemSpacing = 10.dp,
            ) {
                staggeredItems(shown, key = { it.key }) { tile ->
                    CoverWallTile(tile) {
                        val playlistId = tile.playlistId
                        val tileSong = tile.song
                        when {
                            playlistId != null -> onOpenPlaylist(playlistId)
                            tileSong != null -> viewModel.playFrom(library.favorites, tileSong)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CoverWallTile(tile: CoverWall.Tile, onClick: () -> Unit) {
    val context = LocalContext.current
    // 采样加载：墙砖只需约 320px，Coil 按目标尺寸解码并走内存/磁盘缓存，
    // 原图多大都不进内存，滚动不爆、不卡
    val model = remember(tile.coverUrl) {
        tile.coverUrl?.let { url ->
            ImageRequest.Builder(context).data(url).size(320).build()
        }
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
        modifier = Modifier.fillMaxWidth()
            .highlightClickable(shape = RoundedCornerShape(16.dp), onClick = onClick),
    ) {
        Column {
            CoverImage(
                model = model,
                contentDescription = tile.title,
                modifier = Modifier.fillMaxWidth().aspectRatio(tile.aspectRatio),
                shape = RoundedCornerShape(0.dp),
            )
            Text(
                text = tile.title,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 8.dp),
            )
            Text(
                text = listOf(
                    tile.subtitle,
                    "歌单 · ${tile.subtitle}",
                )[(tile.kind == CoverWall.Kind.PLAYLIST).asBit()],
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
            )
        }
    }
}

// -------------------------------------------------------------- 时间线回放

@Composable
private fun TimelinePage(viewModel: LibraryExtrasViewModel) {
    val library by viewModel.librarySnapshot.collectAsStateWithLifecycle()
    val stats by viewModel.statsSnapshot.collectAsStateWithLifecycle()
    val events = remember(library.recents, stats) {
        TimelineReplay.events(library.recents, stats)
    }
    if (events.isEmpty()) {
        VisualEmptyHint("还没有播放记录。听几首歌再回来，这里会长出一条时间线。")
        return
    }
    var index by rememberSaveable(events.size) { mutableIntStateOf(events.lastIndex) }
    val safeIndex = index.coerceIn(0, events.lastIndex)
    val event = events[safeIndex]
    val dateFormat = remember { SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.CHINA) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = dateFormat.format(Date(event.atMs)),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(14.dp))
        CoverImage(
            model = event.song.coverUrl,
            contentDescription = event.song.title,
            modifier = Modifier.size(220.dp)
                .highlightClickable(shape = RoundedCornerShape(20.dp)) {
                    viewModel.playFrom(events.map { it.song }, event.song)
                },
            shape = RoundedCornerShape(20.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = event.song.title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        Text(
            text = listOfNotNull(event.song.artist, event.song.album)
                .joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val detail = listOfNotNull(
            event.playCount?.let { "累计听过 $it 次" },
            event.listenedMs?.let { "共听了 ${formatListened(it)}" },
        ).joinToString(" · ")
        detail.takeIf { it.isNotEmpty() }?.let { shown ->
            Text(
                text = shown,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = { index = (safeIndex - 1).coerceAtLeast(0) },
                enabled = safeIndex > 0,
            ) {
                Icon(Icons.Filled.ChevronLeft, contentDescription = "更早一首")
            }
            IconButton(
                onClick = { viewModel.playFrom(events.map { it.song }, event.song) },
                modifier = Modifier.size(56.dp),
            ) {
                Icon(
                    Icons.Filled.PlayArrow,
                    contentDescription = "播放这首",
                    modifier = Modifier.size(34.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            IconButton(
                onClick = { index = (safeIndex + 1).coerceAtMost(events.lastIndex) },
                enabled = safeIndex < events.lastIndex,
            ) {
                Icon(Icons.Filled.ChevronRight, contentDescription = "更晚一首")
            }
        }
        Spacer(Modifier.height(8.dp))
        Slider(
            value = TimelineReplay.fractionOf(events, safeIndex),
            onValueChange = { fraction ->
                val span = events.last().atMs - events.first().atMs
                val target = events.first().atMs + (span * fraction).toLong()
                index = TimelineReplay.nearestIndex(events, target)
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth()) {
            Text(
                text = dateFormat.format(Date(events.first().atMs)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${safeIndex + 1} / ${events.size}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = dateFormat.format(Date(events.last().atMs)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.End,
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = "每首歌只在它最近一次被听的时刻出现一次（最近播放与听歌统计合并，" +
                "同曲不重复）。拖动滑杆回到那一天，点封面就能再听一遍。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun formatListened(ms: Long): String {
    val minutes = ms / 60_000L
    return when {
        minutes < 1L -> "不到 1 分钟"
        minutes < 60L -> "$minutes 分钟"
        else -> "${minutes / 60} 小时 ${minutes % 60} 分钟"
    }
}

// -------------------------------------------------------------- 歌手关系图

@Composable
private fun RelationsPage(
    viewModel: LibraryExtrasViewModel,
    onOpenArtistByRef: (String, String?, String) -> Unit,
) {
    val library by viewModel.librarySnapshot.collectAsStateWithLifecycle()
    val graph = remember(library) {
        val songs = (library.favorites +
            library.playlists.flatMap { it.songs } +
            library.recents.map { it.song })
            .distinctBy { it.source.name to it.id }
        ArtistRelationGraph.fromSongs(songs)
    }
    (graph.nodes.size < 2 || graph.edges.isEmpty()).takeIf { it }?.let {
        VisualEmptyHint(
            "关系还没长出来。收藏或歌单里有合作歌曲、或同一张专辑里" +
                "出现不同歌手时，这里会把他们连起来。",
        )
    }
    (graph.nodes.size >= 2 && graph.edges.isNotEmpty()).takeIf { it }?.let {
        LazyColumn(
            state = rememberRetainedLazyListState("library:visuals:relations"),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                ArtistRelationGraphView(graph) { node ->
                    onOpenArtistByRef(node.platform.apiValue, node.artistId, node.name)
                }
            }
            item {
                Text(
                    text = "依据：同一首歌里出现的歌手记为合作；出现在同一张专辑里的" +
                        "不同歌手记为同专辑。数据来自你的收藏、歌单与最近播放，" +
                        "歌手名按展示串拆分，点节点进歌手页。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(graph.edges, key = { "${it.a}|${it.b}|${it.kind}" }) { edge ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${edge.a} — ${edge.b}",
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = edge.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

/** 关系图画布：中心节点 + 环绕节点，连线粗细随关系权重。布局是确定性的（见 [
 * ArtistRelationGraph.layout]），不做力导向模拟。 */
@Composable
internal fun ArtistRelationGraphView(
    graph: ArtistRelationGraph.Graph,
    onNodeClick: (ArtistRelationGraph.Node) -> Unit,
) {
    val positions = remember(graph) { ArtistRelationGraph.layout(graph) }
    val lineColor = MaterialTheme.colorScheme.primary
    val maxAppearances = graph.nodes.maxOfOrNull { it.appearances } ?: 1
    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth().aspectRatio(1f)
            .background(
                MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                RoundedCornerShape(20.dp),
            ),
    ) {
        val widthPx = with(LocalDensity.current) { maxWidth.toPx() }
        val heightPx = with(LocalDensity.current) { maxHeight.toPx() }
        Canvas(Modifier.fillMaxSize()) {
            for (edge in graph.edges) {
                val a = positions[edge.a] ?: continue
                val b = positions[edge.b] ?: continue
                drawLine(
                    color = lineColor.copy(
                        alpha = (0.18f + 0.14f * edge.weight).coerceAtMost(0.75f),
                    ),
                    start = Offset(a.first * widthPx, a.second * heightPx),
                    end = Offset(b.first * widthPx, b.second * heightPx),
                    strokeWidth = (1.5f + edge.weight).coerceAtMost(7f),
                    cap = StrokeCap.Round,
                )
            }
        }
        for (node in graph.nodes) {
            val (fx, fy) = positions[node.name] ?: continue
            val nodeSize = (44 + 30 * node.appearances / maxAppearances).dp
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .offset(
                        // 列宽比圆宽 28dp（给名字留位），圆心对齐要多退 14dp
                        x = maxWidth * fx - nodeSize / 2 - 14.dp,
                        y = maxHeight * fy - nodeSize / 2,
                    )
                    .size(width = nodeSize + 28.dp, height = nodeSize + 22.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.88f),
                    modifier = Modifier.size(nodeSize)
                        .highlightClickable(shape = CircleShape) { onNodeClick(node) },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        node.avatarUrl?.let { avatarUrl ->
                            CoverImage(
                                model = avatarUrl,
                                contentDescription = node.name,
                                modifier = Modifier.fillMaxSize(),
                                shape = CircleShape,
                            )
                        }
                        (node.avatarUrl == null).takeIf { it }?.let {
                            Text(
                                text = node.name.take(2),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimary,
                                maxLines = 1,
                            )
                        }
                    }
                }
                Text(
                    text = node.name,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

// -------------------------------------------------------------- 心情日历

@Composable
private fun MoodCalendarPage(viewModel: LibraryExtrasViewModel) {
    val diary by viewModel.diaryEntries.collectAsStateWithLifecycle()
    val stats by viewModel.statsSnapshot.collectAsStateWithLifecycle()
    val today = remember { Calendar.getInstance() }
    var year by rememberSaveable { mutableIntStateOf(today.get(Calendar.YEAR)) }
    var month by rememberSaveable { mutableIntStateOf(today.get(Calendar.MONTH)) }
    var selectedDay by rememberSaveable { mutableStateOf<Long?>(null) }

    val grid = remember(year, month) { monthGridDayStarts(year, month) }
    val cells = remember(grid, diary, stats) {
        MoodCalendar.cells(grid, diary, stats.days)
    }
    val todayStart = remember {
        Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }
    val isCurrentMonth = year == today.get(Calendar.YEAR) &&
        month == today.get(Calendar.MONTH)
    val selected = cells.firstOrNull { it.dayStartMs == selectedDay }

    LazyColumn(
        state = rememberRetainedLazyListState("library:visuals:mood"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = {
                    // 月份回绕：1 月往前退一年，其余只退一月
                    year -= (month == 0).asBit()
                    month = (month + 11) % 12
                    selectedDay = null
                }) {
                    Icon(Icons.Filled.ChevronLeft, contentDescription = "上个月")
                }
                Text(
                    text = "${year}年${month + 1}月",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = {
                        year += (month == 11).asBit()
                        month = (month + 1) % 12
                        selectedDay = null
                    },
                    enabled = !isCurrentMonth,
                ) {
                    Icon(Icons.Filled.ChevronRight, contentDescription = "下个月")
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth()) {
                listOf("一", "二", "三", "四", "五", "六", "日").forEach { label ->
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        items(cells.chunked(7), key = { row ->
            row.firstOrNull { it.dayStartMs != null }?.dayStartMs ?: 0L
        }) { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                row.forEach { cell ->
                    MoodDayCell(
                        cell = cell,
                        isToday = cell.dayStartMs == todayStart,
                        isFuture = (cell.dayStartMs ?: 0L) > todayStart,
                        selected = cell.dayStartMs != null &&
                            cell.dayStartMs == selectedDay,
                        modifier = Modifier.weight(1f),
                        onClick = { selectedDay = cell.dayStartMs },
                    )
                }
                repeat(7 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        item {
            Text(
                text = "格子底色越深，那天听得越久（当月内比较）；小圆点是写了心情的日子。" +
                    "点一天看详情。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            MoodDayDetail(selected)
        }
    }
}

@Composable
private fun MoodDayCell(
    cell: MoodCalendar.Cell,
    isToday: Boolean,
    isFuture: Boolean,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val dayStart = cell.dayStartMs
    if (dayStart == null) {
        Spacer(modifier.aspectRatio(0.9f))
        return
    }
    val dayOfMonth = remember(dayStart) {
        Calendar.getInstance().apply { timeInMillis = dayStart }
            .get(Calendar.DAY_OF_MONTH)
    }
    val base = MaterialTheme.colorScheme.primary
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = when {
            selected -> base.copy(alpha = 0.85f)
            cell.intensity > 0f -> base.copy(alpha = 0.12f + 0.45f * cell.intensity)
            else -> MaterialTheme.colorScheme.surface.copy(alpha = 0.55f)
        },
        modifier = modifier.aspectRatio(0.9f)
            .highlightClickable(shape = RoundedCornerShape(12.dp), onClick = onClick),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = dayOfMonth.toString(),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = listOf(
                    FontWeight.Normal,
                    FontWeight.Bold,
                )[isToday.asBit()],
                color = when {
                    selected -> MaterialTheme.colorScheme.onPrimary
                    isFuture -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                    else -> MaterialTheme.colorScheme.onSurface
                },
            )
            Box(
                Modifier.padding(top = 3.dp).size(6.dp).background(
                    // 圆点颜色表：0 无心情透明 / 1 有心情 / 2 有心情且选中
                    color = listOf(
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0f),
                        MaterialTheme.colorScheme.tertiary,
                        MaterialTheme.colorScheme.onPrimary,
                    )[
                        cell.hasNote.asBit() +
                            (cell.hasNote && selected).asBit()
                    ],
                    shape = CircleShape,
                ),
            )
        }
    }
}

@Composable
private fun MoodDayDetail(cell: MoodCalendar.Cell?) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
            val dayStartMs = cell?.dayStartMs
            if (cell == null || dayStartMs == null) {
                Text(
                    text = "点一个日子，看看那天的心情和歌。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }
            val dateFormat = remember {
                SimpleDateFormat("yyyy年M月d日", Locale.CHINA)
            }
            Text(
                text = dateFormat.format(Date(dayStartMs)),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(8.dp))
            val note = cell.entry?.moodNote?.takeIf { it.isNotBlank() }
            note?.let { note ->
                Text(text = "「$note」", style = MaterialTheme.typography.bodyLarge)
                val valence = remember(note) { MoodCalendar.noteValence(note) }
                valence?.let { valence ->
                    Text(
                        text = when {
                            valence > 0.25f -> "字里行间透着一点亮（关键词粗估，仅供参考）"
                            valence < -0.25f -> "这天的话有点沉，抱抱你（关键词粗估，仅供参考）"
                            else -> "语气平平淡淡的（关键词粗估，仅供参考）"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            (note == null).takeIf { it }?.let {
                Text(
                    text = "这天没有写心情。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val listenedMs = cell.stat?.listenedMs ?: cell.entry?.listenedMs ?: 0L
            val playCount = cell.stat?.playCount ?: cell.entry?.playCount ?: 0
            (listenedMs > 0L || playCount > 0).takeIf { it }?.let {
                Text(
                    text = "那天听了 ${formatListened(listenedMs)} · $playCount 次",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            (listenedMs <= 0L && playCount <= 0 && cell.entry == null)
                .takeIf { it }?.let {
                Text(
                    text = "这天也没有听歌记录，安安静静的一天。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            val entry = cell.entry
            val topSong = entry?.topSongTitle
            topSong?.takeIf { it.isNotBlank() }?.let { shown ->
                Text(
                    text = "那天最常听：《$shown》" +
                        (entry?.topSongArtist?.let { " · $it" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

/** 月历格子：周一为一周之首，补位为 null；dayStart 按本地时区算（夏令时安全） */
private fun monthGridDayStarts(year: Int, month: Int): List<Long?> {
    val first = Calendar.getInstance().apply {
        clear()
        set(year, month, 1)
    }
    // Calendar.DAY_OF_WEEK: 周日=1 … 周六=7；换成周一=0 … 周日=6
    val leadingBlanks = (first.get(Calendar.DAY_OF_WEEK) + 5) % 7
    val daysInMonth = first.getActualMaximum(Calendar.DAY_OF_MONTH)
    val grid = ArrayList<Long?>(leadingBlanks + daysInMonth)
    repeat(leadingBlanks) { grid.add(null) }
    val cursor = first.clone() as Calendar
    repeat(daysInMonth) {
        grid.add(cursor.timeInMillis)
        cursor.add(Calendar.DAY_OF_MONTH, 1)
    }
    return grid
}
