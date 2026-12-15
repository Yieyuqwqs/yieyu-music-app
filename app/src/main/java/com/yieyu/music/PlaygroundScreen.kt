package com.yieyu.music

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.DualEarLogic
import com.yieyu.core.domain.model.EarSide
import com.yieyu.core.domain.model.ListeningDiaryLogic
import com.yieyu.core.domain.model.Mood
import com.yieyu.core.domain.model.OutputKind
import com.yieyu.core.domain.model.SceneKind
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.player.EarState
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.rememberRetainedLazyListState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 玩法大板块：情绪电台 / 歌单时光机 / 双耳双歌 / 听歌日记 /蓝牙场景。入口在资料库「资料库工具」，
 * 大板块进来再分小板块，不把五件事塞进一页。 */

private enum class PlaygroundPage(val title: String) {
    HOME("玩法"),
    MOOD("情绪电台"),
    TIME_MACHINE("歌单时光机"),
    DUAL_EAR("双耳双歌"),
    DIARY("听歌日记"),
    SCENE("蓝牙场景"),
}

@Composable
internal fun PlaygroundHost(
    onMessage: (String) -> Unit,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
    viewModel: PlaygroundViewModel = hiltViewModel(),
) {
    var pageName by rememberSaveable { mutableStateOf(PlaygroundPage.HOME.name) }
    val page = PlaygroundPage.entries.firstOrNull { it.name == pageName }
        ?: PlaygroundPage.HOME
    if (page != PlaygroundPage.HOME) {
        BackHandler { pageName = PlaygroundPage.HOME.name }
        Column(Modifier.fillMaxSize()) {
            SimpleTopBar(title = page.title, onBack = { pageName = PlaygroundPage.HOME.name })
            when (page) {
                PlaygroundPage.MOOD -> MoodPage(viewModel, onOpenArtist, onOpenAlbum)
                PlaygroundPage.TIME_MACHINE ->
                    TimeMachinePage(viewModel, onOpenArtist, onOpenAlbum)
                PlaygroundPage.DUAL_EAR -> DualEarPage(viewModel, onMessage)
                PlaygroundPage.DIARY -> DiaryPage(viewModel, onMessage)
                PlaygroundPage.SCENE -> ScenePage(viewModel, onMessage)
                PlaygroundPage.HOME -> Unit
            }
        }
        return
    }
    LazyColumn(
        state = rememberRetainedLazyListState("library:playground"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item {
            Text(
                "挑一个慢慢玩，不赶时间。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }
        item {
            PlaygroundCard(
                icon = Icons.Filled.Radio,
                title = "情绪电台",
                subtitle = "按本地分析的 BPM / 调性 / 能量组歌",
            ) { pageName = PlaygroundPage.MOOD.name }
        }
        item {
            PlaygroundCard(
                icon = Icons.Filled.History,
                title = "歌单时光机",
                subtitle = "按发行年份 / 年代翻你的收藏",
            ) { pageName = PlaygroundPage.TIME_MACHINE.name }
        }
        item {
            PlaygroundCard(
                icon = Icons.Filled.Headphones,
                title = "双耳双歌",
                subtitle = "左耳一首、右耳一首，同时播",
            ) { pageName = PlaygroundPage.DUAL_EAR.name }
        }
        item {
            PlaygroundCard(
                icon = Icons.Filled.Book,
                title = "听歌日记",
                subtitle = "每天听了什么，再留一句话",
            ) { pageName = PlaygroundPage.DIARY.name }
        }
        item {
            // 一起听歌：双人同步需要一台中继服务器转发队列/进度消息，目前没有可部署的
            // 服务器，入口如实说明、不做假房间；有服务器后客户端+服务端一起接
            PlaygroundCard(
                icon = Icons.Filled.Group,
                title = "一起听歌（待服务器）",
                subtitle = "双人同步队列与进度 · 需要中继服务器，暂未开放",
            ) {
                onMessage("一起听歌需要一台中继服务器同步两边的队列和进度，现在还没有可部署的服务器，所以暂未开放；有服务器后就能接上")
            }
        }
        item {
            PlaygroundCard(
                icon = Icons.Filled.Bluetooth,
                title = "蓝牙场景",
                subtitle = "耳机 / 音箱各一套音量与 EQ，自动切换",
            ) { pageName = PlaygroundPage.SCENE.name }
        }
    }
}

@Composable
private fun PlaygroundCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun HintText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
    )
}

// 情绪电台

@Composable
private fun MoodPage(
    viewModel: PlaygroundViewModel,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
) {
    val library by viewModel.librarySnapshot.collectAsStateWithLifecycle()
    val features by viewModel.features.collectAsStateWithLifecycle()
    val nowPlaying = rememberNowPlaying(viewModel.playbackState)
    var moodName by rememberSaveable { mutableStateOf(Mood.BRIGHT.name) }
    val mood = Mood.entries.firstOrNull { it.name == moodName } ?: Mood.BRIGHT
    var seed by rememberSaveable { mutableIntStateOf(0) }
    var showFallback by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) { viewModel.refreshFeatures() }

    val result = remember(library, features, mood, seed) {
        viewModel.moodRadio(mood, seed)
    }
    val fallback = remember(library, showFallback) {
        showFallback.takeIf { it }?.let { viewModel.fallbackRecent() }
            ?: emptyList()
    }

    LazyColumn(
        state = rememberRetainedLazyListState("library:playground:mood"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item { SectionLabel("选一台") }
        item {
            Column(Modifier.padding(horizontal = 16.dp)) {
                Mood.entries.chunked(2).forEach { row ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                    ) {
                        row.forEach { entry ->
                            val selected = entry == mood
                            Surface(
                                onClick = { moodName = entry.name },
                                shape = RoundedCornerShape(14.dp),
                                color = listOf(
                                    MaterialTheme.colorScheme.surface
                                        .copy(alpha = 0.84f),
                                    MaterialTheme.colorScheme.primary
                                        .copy(alpha = 0.18f),
                                )[selected.asBit()],
                                modifier = Modifier.weight(1f),
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                                    Text(
                                        entry.label,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = listOf(
                                            MaterialTheme.colorScheme.onSurface,
                                            MaterialTheme.colorScheme.primary,
                                        )[selected.asBit()],
                                    )
                                    Text(
                                        entry.tagline,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                    )
                                }
                            }
                        }
                        (row.size == 1).takeIf { it }?.let {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        item { SectionLabel("这台歌") }
        when {
            result == null -> item {
                HintText("正在读本地分析数据…")
            }
            !result.hasAnalysis -> item {
                Column {
                    HintText(
                        "还没有可用的分析数据（资料库 ${result.poolCount} 首，" +
                            "已分析 0 首）。情绪电台只用真的测过的 BPM / 调性 / 能量组歌，" +
                            "不拿没测过的歌冒充。先正常听一段时间歌，播放时会在本地慢慢分析，" +
                            "攒够了这里自然就有歌了。",
                    )
                    showFallback.takeUnless { it }?.let {
                        OutlinedButton(
                            onClick = { showFallback = true },
                            modifier = Modifier.padding(horizontal = 20.dp),
                        ) {
                            Text("先用最近常听垫一垫（未按情绪筛）")
                        }
                    }
                }
            }
            else -> {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "已分析 ${result.analyzedCount} / ${result.poolCount} 首 · " +
                                "按贴合度排，每首的依据写在歌名下面",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { seed++ }) {
                            Icon(Icons.Filled.Refresh, contentDescription = "换一批")
                        }
                        TextButton(
                            onClick = {
                                viewModel.playAll(result.tracks.map { it.song })
                            },
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null)
                            Text("播放全部")
                        }
                    }
                }
                itemsIndexed(
                    result.tracks,
                    key = { index, track -> "${track.song.identityKey()}#$index" },
                ) { _, track ->
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        SongLine(
                            song = track.song,
                            highlighted = nowPlaying.highlighted(track.song),
                            buffering = nowPlaying.buffering(track.song),
                            onClick = {
                                viewModel.playFrom(
                                    result.tracks.map { it.song },
                                    track.song,
                                )
                            },
                            onOpenArtist = onOpenArtist,
                            onOpenAlbum = onOpenAlbum,
                        )
                        Text(
                            track.reason,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 12.dp, top = 2.dp),
                        )
                    }
                }
            }
        }
        (showFallback && fallback.isNotEmpty()).takeIf { it }?.let {
            item { SectionLabel("最近常听（未按情绪筛，只是垫一垫）") }
            item {
                TextButton(
                    onClick = { viewModel.playAll(fallback) },
                    modifier = Modifier.padding(horizontal = 12.dp),
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null)
                    Text("播放全部")
                }
            }
            itemsIndexed(
                fallback,
                key = { index, song -> "fallback:${song.identityKey()}#$index" },
            ) { _, song ->
                SongLine(
                    song = song,
                    highlighted = nowPlaying.highlighted(song),
                    buffering = nowPlaying.buffering(song),
                    onClick = { viewModel.playFrom(fallback, song) },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    onOpenArtist = onOpenArtist,
                    onOpenAlbum = onOpenAlbum,
                )
            }
        }
    }
}

// 歌单时光机

@Composable
private fun TimeMachinePage(
    viewModel: PlaygroundViewModel,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
) {
    val library by viewModel.librarySnapshot.collectAsStateWithLifecycle()
    val nowPlaying = rememberNowPlaying(viewModel.playbackState)
    val result = remember(library) { viewModel.timeMachine() }
    val years = remember(library) { viewModel.timeMachineYears() }
    var openDecade by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedYear by rememberSaveable { mutableStateOf<Int?>(null) }
    val yearSongs = remember(library, selectedYear) {
        selectedYear?.let { viewModel.timeMachineSongsOfYear(it) } ?: emptyList()
    }

    // 年份详情与年代详情是同一张歌单列表，只差标题与数据来源
    val openGroup = result.groups.firstOrNull {
        (it.decade?.toString() ?: "unknown") == openDecade
    }
    val detail = when {
        selectedYear != null -> Triple("$selectedYear 年", yearSongs, "year:$selectedYear")
        openGroup != null -> Triple(openGroup.label, openGroup.songs, "era:${openGroup.label}")
        else -> null
    }
    detail?.let { detail ->
        val closeDetail = {
            selectedYear = null
            openDecade = null
        }
        BackHandler { closeDetail() }
        TimeMachineSongList(
            title = detail.first,
            songs = detail.second,
            stateKey = detail.third,
            nowPlaying = nowPlaying,
            onBack = closeDetail,
            onPlayAll = { viewModel.playAll(detail.second) },
            onPlayFrom = { song -> viewModel.playFrom(detail.second, song) },
            onOpenArtist = onOpenArtist,
            onOpenAlbum = onOpenAlbum,
        )
        return
    }

    LazyColumn(
        state = rememberRetainedLazyListState("library:playground:timemachine"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item {
            HintText(
                "按专辑发行年份分组。已知年份 ${result.knownCount} 首，" +
                    "未知 ${result.unknownCount} 首（共 ${result.poolCount} 首）。" +
                    "年份只认真元数据：网易云专辑信息和本地文件标签，" +
                    "没有的如实归「年份未知」，不猜。老收藏大多没带年份，" +
                    "从专辑页重新收藏/加入歌单后会带上。",
            )
        }
        (result.poolCount == 0).takeIf { it }?.let {
            item { HintText("资料库里还没有歌。先收藏几首，再回来坐时光机。") }
        }
        years.isNotEmpty().takeIf { it }?.let {
            item { SectionLabel("按年份") }
            item {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    modifier = Modifier.padding(vertical = 6.dp),
                ) {
                    items(years, key = { it.first }) { (year, count) ->
                        Surface(
                            onClick = { selectedYear = year },
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                        ) {
                            Text(
                                "$year · $count 首",
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier.padding(
                                    horizontal = 14.dp, vertical = 8.dp,
                                ),
                            )
                        }
                    }
                }
            }
            item { SectionLabel("按年代") }
        }
        items(result.groups, key = { it.decade?.toString() ?: "unknown" }) { group ->
            Surface(
                onClick = { openDecade = group.decade?.toString() ?: "unknown" },
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                modifier = Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CoverImage(
                        model = group.songs.firstOrNull()?.coverUrl,
                        contentDescription = null,
                        modifier = Modifier.size(48.dp),
                        shape = RoundedCornerShape(10.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(group.label, style = MaterialTheme.typography.titleSmall)
                        Text(
                            listOfNotNull(
                                "${group.songs.size} 首",
                                group.yearSpan?.let { " · ${it.first}–${it.last}" },
                                " · 平台没给年份，不硬猜"
                                    .takeIf { group.decade == null },
                            ).joinToString(""),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { viewModel.playAll(group.songs) }) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = "播放全部")
                    }
                }
            }
        }
    }
}

/** 时光机详情歌单：某一年或某个年代共用，点歌以整组为队列播放 */
@Composable
private fun TimeMachineSongList(
    title: String,
    songs: List<Song>,
    stateKey: String,
    nowPlaying: NowPlaying,
    onBack: () -> Unit,
    onPlayAll: () -> Unit,
    onPlayFrom: (Song) -> Unit,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        SimpleTopBar(
            title = "$title · ${songs.size} 首",
            onBack = onBack,
        ) {
            TextButton(onClick = onPlayAll) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null)
                Text("播放全部")
            }
        }
        songs.isEmpty().takeIf { it }?.let {
            HintText("这一组现在没有歌了，返回再挑一个年份或年代吧。")
        }
        LazyColumn(
            state = rememberRetainedLazyListState(
                "library:playground:$stateKey",
                itemCount = songs.size,
            ),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 16.dp),
        ) {
            itemsIndexed(
                songs,
                key = { index, song -> "${song.identityKey()}#$index" },
            ) { _, song ->
                SongLine(
                    song = song,
                    highlighted = nowPlaying.highlighted(song),
                    buffering = nowPlaying.buffering(song),
                    onClick = { onPlayFrom(song) },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    onOpenArtist = onOpenArtist,
                    onOpenAlbum = onOpenAlbum,
                    trailing = {
                        Text(
                            song.releaseYear?.toString() ?: "年份未知",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(end = 8.dp),
                        )
                    },
                )
            }
        }
    }
}

// 双耳双歌

@Composable
private fun DualEarPage(
    viewModel: PlaygroundViewModel,
    onMessage: (String) -> Unit,
) {
    val library by viewModel.librarySnapshot.collectAsStateWithLifecycle()
    val dual by viewModel.dualEarState.collectAsStateWithLifecycle()
    var pickingSide by rememberSaveable { mutableStateOf<String?>(null) }
    val pool = remember(library) { viewModel.pool() }
    val sameSong = DualEarLogic.isSameSong(dual.left.song, dual.right.song)

    LazyColumn(
        state = rememberRetainedLazyListState("library:playground:dualear"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item {
            HintText(
                "戴上耳机效果才对：左耳一首、右耳一首，各自下混到一侧声道。" +
                    "开始双耳会暂停主播放器；重新播放主播放器时双耳会自动让路。" +
                    "每只耳朵按资料库队列续播（模式可在卡片里切换），" +
                    "通知栏/锁屏有左右耳各自的播停与下一首（需通知权限）。",
            )
        }
        sameSong.takeIf { it }?.let {
            item {
                HintText("左右耳现在是同一首，换一首才有双耳的乐趣哦。")
            }
        }
        item {
            EarCard(
                side = EarSide.LEFT,
                state = dual.left,
                onPick = { pickingSide = EarSide.LEFT.name },
                onToggle = { viewModel.dualToggle(EarSide.LEFT) },
                onNext = { viewModel.dualNext(EarSide.LEFT) },
                onCycleMode = { viewModel.dualCycleMode(EarSide.LEFT) },
                onVolume = { viewModel.dualSetVolume(EarSide.LEFT, it) },
                onSeek = { viewModel.dualSeek(EarSide.LEFT, it) },
            )
        }
        item {
            EarCard(
                side = EarSide.RIGHT,
                state = dual.right,
                onPick = { pickingSide = EarSide.RIGHT.name },
                onToggle = { viewModel.dualToggle(EarSide.RIGHT) },
                onNext = { viewModel.dualNext(EarSide.RIGHT) },
                onCycleMode = { viewModel.dualCycleMode(EarSide.RIGHT) },
                onVolume = { viewModel.dualSetVolume(EarSide.RIGHT, it) },
                onSeek = { viewModel.dualSeek(EarSide.RIGHT, it) },
            )
        }
        item { SectionLabel("一起控制") }
        item {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = { viewModel.dualPlayBoth() },
                    enabled = dual.active,
                    modifier = Modifier.weight(1f).testTag("dualEarPlayBoth"),
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null)
                    Text("两耳一起播")
                }
                OutlinedButton(
                    onClick = { viewModel.dualPauseBoth() },
                    enabled = dual.active,
                    modifier = Modifier.weight(1f).testTag("dualEarPauseBoth"),
                ) {
                    Icon(Icons.Filled.Pause, contentDescription = null)
                    Text("两耳暂停")
                }
            }
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = { viewModel.dualSwap() },
                    enabled = dual.active,
                    modifier = Modifier.weight(1f).testTag("dualEarSwap"),
                ) {
                    Icon(Icons.Filled.SwapHoriz, contentDescription = null)
                    Text("左右互换")
                }
                OutlinedButton(
                    onClick = {
                        viewModel.dualStop()
                        onMessage("双耳已停止")
                    },
                    enabled = dual.active,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("退出双耳")
                }
            }
        }
    }

    val side = EarSide.entries.firstOrNull { it.name == pickingSide }
    side?.let { side ->
        SongPickerDialog(
            title = "给${side.label}选一首",
            pool = pool,
            onDismiss = { pickingSide = null },
            onPick = { song ->
                pickingSide = null
                viewModel.dualPlay(side, song)
            },
        )
    }
}

@Composable
internal fun EarCard(
    side: EarSide,
    state: EarState,
    onPick: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit,
    onCycleMode: () -> Unit,
    onVolume: (Float) -> Unit,
    onSeek: (Long) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    side.label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onPick,
                    modifier = Modifier.testTag("dualEarPick-${side.name}"),
                ) {
                    Text(
                        listOf("换一首", "选一首")[(state.song == null).asBit()],
                    )
                }
            }
            val song = state.song
            (song == null).takeIf { it }?.let {
                Text(
                    "还没选歌",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            song?.let { song ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CoverImage(
                        model = song.coverUrl,
                        contentDescription = null,
                        modifier = Modifier.size(44.dp),
                        shape = RoundedCornerShape(10.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            song.title,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            song.artist,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = onToggle,
                        modifier = Modifier.testTag("dualEarToggle-${side.name}"),
                    ) {
                        Icon(
                            imageVector = listOf(
                                Icons.Filled.PlayArrow,
                                Icons.Filled.Pause,
                            )[state.isPlaying.asBit()],
                            contentDescription = listOf("播放", "暂停")[
                                state.isPlaying.asBit()
                            ],
                        )
                    }
                    IconButton(
                        onClick = onNext,
                        enabled = state.queueSize > 1,
                        modifier = Modifier.testTag("dualEarNext-${side.name}"),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.SkipNext,
                            contentDescription = "${side.label}下一首",
                        )
                    }
                }
                state.isBuffering.takeIf { it }?.let {
                    Text(
                        "缓冲中…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                state.sourceSwitchNote?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                state.error?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                // 进度：拖动时本地值优先，松手才 seek（跟手不跳）
                var dragValue by remember(song.identityKey()) {
                    mutableFloatStateOf(-1f)
                }
                val duration = state.durationMs.coerceAtLeast(1L)
                val progress = dragValue.takeIf { it >= 0f }
                    ?: (state.positionMs.toFloat() / duration).coerceIn(0f, 1f)
                Slider(
                    value = progress,
                    modifier = Modifier.testTag("dualEarProgress-${side.name}"),
                    onValueChange = { dragValue = it },
                    onValueChangeFinished = {
                        dragValue.takeIf { it >= 0f }
                            ?.let { onSeek((it * duration).toLong()) }
                        dragValue = -1f
                    },
                )
                Row {
                    Text(
                        formatMs(state.positionMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        formatMs(state.durationMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    // 队列文案表：0 没选歌 / 1 单曲 / 2 多首队列
                    text = listOf(
                        "选歌后按资料库队列续播",
                        "单曲队列（资料库里多收藏几首就能续播）",
                        "队列 ${state.queueIndex + 1}/${state.queueSize} · 播完自动下一首",
                    )[
                        (state.queueSize > 1).asBit() * 2 +
                            (state.queueSize <= 1 && state.song != null).asBit()
                    ],
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onCycleMode) {
                    Text("模式：${state.mode.label}")
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "音量",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = state.volume,
                    onValueChange = onVolume,
                    valueRange = DualEarLogic.MIN_VOLUME..DualEarLogic.MAX_VOLUME,
                    modifier = Modifier.weight(1f).testTag("dualEarVolume-${side.name}"),
                )
                Text(
                    "${(state.volume * 100).toInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SongPickerDialog(
    title: String,
    pool: List<Song>,
    onDismiss: () -> Unit,
    onPick: (Song) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(pool, query) {
        query.takeIf { it.isNotBlank() }?.let { keyword ->
            pool.filter {
                it.title.contains(keyword, ignoreCase = true) ||
                    it.artist.contains(keyword, ignoreCase = true)
            }
        } ?: pool
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { Text("搜歌名 / 歌手") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                filtered.isEmpty().takeIf { it }?.let {
                    Text(
                        listOf(
                            "没找到，换个关键词试试。",
                            "资料库里还没有歌，先收藏几首再来。",
                        )[pool.isEmpty().asBit()],
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                filtered.isNotEmpty().takeIf { it }?.let {
                    LazyColumn(Modifier.height(360.dp)) {
                        itemsIndexed(
                            filtered,
                            key = { index, song -> "${song.identityKey()}#$index" },
                        ) { _, song ->
                            SongLine(
                                song = song,
                                onClick = { onPick(song) },
                                modifier = Modifier.padding(vertical = 3.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

// 听歌日记

@Composable
private fun DiaryPage(
    viewModel: PlaygroundViewModel,
    onMessage: (String) -> Unit,
) {
    val entries by viewModel.diaryEntries.collectAsStateWithLifecycle()
    val stats by viewModel.statsSnapshot.collectAsStateWithLifecycle()
    val library by viewModel.librarySnapshot.collectAsStateWithLifecycle()
    val today = remember(stats, library) { viewModel.todaySummary() }
    val todayEntry = entries.firstOrNull { it.dayStartMs == today.dayStartMs }
    var note by rememberSaveable(today.dayStartMs) {
        mutableStateOf(todayEntry?.moodNote.orEmpty())
    }
    // 已保存的日记被外部更新（如重进页面）时同步输入框，避免旧文本盖新
    LaunchedEffect(todayEntry?.updatedAtMs) {
        todayEntry?.moodNote.orEmpty()
            .takeIf { note.isBlank() && it.isNotBlank() }
            ?.let { note = it }
    }

    LazyColumn(
        state = rememberRetainedLazyListState("library:playground:diary"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item { SectionLabel("今天") }
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                modifier = Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Text(
                        formatDay(today.dayStartMs),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        diarySummaryLine(
                            listenedMs = today.listenedMs,
                            playCount = today.playCount,
                            topTitle = today.topSongTitle,
                            topArtist = today.topSongArtist,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        ListeningDiaryLogic.promptFor(today.listenedMs, today.playCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = note,
                        onValueChange = {
                            note = it.take(ListeningDiaryLogic.MAX_NOTE_LENGTH)
                        },
                        label = { Text("今天的心情，一句就好") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 1,
                        maxLines = 3,
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = {
                            viewModel.saveDiary(note)
                            onMessage("记好了，今天这一页留下了")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            listOf("更新今天的日记", "记下今天")[
                                (todayEntry == null).asBit()
                            ],
                        )
                    }
                    Text(
                        "日记只存在本机，不上传。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }
        item { SectionLabel("往日") }
        val past = entries.filter { it.dayStartMs != today.dayStartMs }
        past.isEmpty().takeIf { it }?.let {
            item { HintText("还没有往日的日记。写下今天，明天这里就有了第一页。") }
        }
        items(past, key = { it.dayStartMs }) { entry ->
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                modifier = Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            formatDay(entry.dayStartMs),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { viewModel.removeDiary(entry.dayStartMs) }) {
                            Text("删除")
                        }
                    }
                    entry.moodNote.takeIf { it.isNotBlank() }?.let { shown ->
                        Text(
                            shown,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                    Text(
                        diarySummaryLine(
                            listenedMs = entry.listenedMs,
                            playCount = entry.playCount,
                            topTitle = entry.topSongTitle,
                            topArtist = entry.topSongArtist,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun diarySummaryLine(
    listenedMs: Long,
    playCount: Int,
    topTitle: String?,
    topArtist: String?,
): String = listOfNotNull(
    listOf(
        "听了 ${formatDuration(listenedMs)} · $playCount 次有效播放",
        "这天没有听歌记录",
    )[(playCount <= 0 && listenedMs <= 0L).asBit()],
    topTitle?.takeIf { it.isNotBlank() }?.let { title ->
        " · 最常听「$title」" +
            topArtist?.takeIf { it.isNotBlank() }
                ?.let { "（$it）" }.orEmpty()
    },
).joinToString("")

// 蓝牙场景

@Composable
private fun ScenePage(
    viewModel: PlaygroundViewModel,
    onMessage: (String) -> Unit,
) {
    val config by viewModel.sceneController.config.collectAsStateWithLifecycle()
    val output by viewModel.sceneController.currentOutput.collectAsStateWithLifecycle()

    LazyColumn(
        state = rememberRetainedLazyListState("library:playground:scene"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item { SectionLabel("当前输出") }
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                modifier = Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                    val current = output
                    (current == null).takeIf { it }?.let {
                        Text(
                            "没读到输出设备",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    current?.let { current ->
                        Text(current.name, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            when {
                                current.hasDeviceProfile ->
                                    "已套用这台设备的专属档案（优先于场景）" +
                                        listOf(
                                            "，系统没给地址、按名字识别（同名共用）",
                                            "，按蓝牙地址识别",
                                        )[current.keyIsAddress.asBit()]
                                current.kind == OutputKind.BLUETOOTH &&
                                    current.scene == null ->
                                    "蓝牙设备还没归类：告诉我它是耳机还是音箱，" +
                                        "之后连接时自动套用对应场景。没归类之前不乱切。"
                                current.scene != null ->
                                    "当前场景：${current.scene.label}"
                                else -> "这个设备不参与场景切换"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        (current.kind == OutputKind.BLUETOOTH &&
                            current.deviceKey != null).takeIf { it }?.let {
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = {
                                    onMessage(
                                        listOf(
                                            "认不出这台设备（系统没给名字/地址），" +
                                                "建不了专属档案",
                                            "已把当前音量与 EQ 存为「${current.name}」" +
                                                "的专属档案，之后连接自动套用",
                                        )[
                                            viewModel.deviceSaveCurrentProfile()
                                                .asBit()
                                        ],
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    listOf(
                                        "为这台设备建专属档案（当前音量与 EQ）",
                                        "用当前音量与 EQ 更新专属档案",
                                    )[current.hasDeviceProfile.asBit()],
                                )
                            }
                        }
                        (current.kind == OutputKind.BLUETOOTH)
                            .takeIf { it }?.let {
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                SceneKind.entries.forEach { kind ->
                                    val assigned =
                                        config.bluetoothAssignments[current.name] == kind
                                    assigned.takeIf { it }?.let {
                                        Button(
                                            onClick = {},
                                            modifier = Modifier.weight(1f),
                                        ) { Text("它是${kind.label}") }
                                    }
                                    assigned.takeUnless { it }?.let {
                                        OutlinedButton(
                                            onClick = {
                                                viewModel.sceneAssign(current.name, kind)
                                                onMessage(
                                                    "记住了，「${current.name}」是${kind.label}",
                                                )
                                            },
                                            modifier = Modifier.weight(1f),
                                        ) { Text("它是${kind.label}") }
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "自动切换",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                "切到耳机/音箱时自动套用各自的音量与 EQ；" +
                                    "切走前会把你当下的调整存回那个场景。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = config.autoSwitch,
                            onCheckedChange = { viewModel.sceneSetAutoSwitch(it) },
                        )
                    }
                }
            }
        }
        item { SectionLabel("两套场景") }
        SceneKind.entries.forEach { kind ->
            item(key = kind.name) {
                val profile = config.profileOf(kind)
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                    modifier = Modifier.fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${kind.label}场景",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            (output?.scene == kind).takeIf { it }?.let {
                                Text(
                                    "使用中",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        Text(
                            "EQ：${listOf("关", "开")[profile.eqEnabled.asBit()]}" +
                                (profile.eqCustomName?.let { " · $it" }
                                    ?: profile.eqPresetName?.let { " · 预设 $it" }
                                    ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "音量",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Slider(
                                value = profile.gain,
                                onValueChange = { viewModel.sceneSetGain(kind, it) },
                                valueRange = 0.1f..2f,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                "${(profile.gain * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(
                                onClick = {
                                    viewModel.sceneSaveCurrentAs(kind)
                                    onMessage("已把当前音量与 EQ 存为${kind.label}场景")
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("保存当前为此场景") }
                            OutlinedButton(
                                onClick = {
                                    viewModel.sceneApplyNow(kind)
                                    onMessage("已套用${kind.label}场景")
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("立即应用") }
                        }
                    }
                }
            }
        }
        config.deviceProfiles.isNotEmpty().takeIf { it }?.let {
            item { SectionLabel("每台设备的专属档案") }
            items(
                config.deviceProfiles.values.toList(),
                key = { it.deviceKey },
            ) { device ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                    modifier = Modifier.fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    device.displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    listOf(
                                        "按名字识别（同名共用）",
                                        "按蓝牙地址识别",
                                    )[device.keyIsAddress.asBit()] +
                                        " · EQ：" +
                                        listOf("关", "开")[
                                            device.profile.eqEnabled.asBit()
                                        ] +
                                        (device.profile.eqCustomName?.let { " · $it" }
                                            ?: device.profile.eqPresetName
                                                ?.let { " · 预设 $it" }
                                            ?: ""),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme
                                        .onSurfaceVariant,
                                )
                            }
                            (output?.deviceKey == device.deviceKey)
                                .takeIf { it }?.let {
                                Text(
                                    "使用中",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "音量",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Slider(
                                value = device.profile.gain,
                                onValueChange = {
                                    viewModel.deviceSetGain(device.deviceKey, it)
                                },
                                valueRange = 0.1f..2f,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                "${(device.profile.gain * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(
                                onClick = {
                                    viewModel.deviceApplyProfileNow(
                                        device.deviceKey,
                                    )
                                    onMessage(
                                        "已套用「${device.displayName}」的专属档案",
                                    )
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("立即应用") }
                            OutlinedButton(
                                onClick = {
                                    viewModel.deviceDeleteProfile(
                                        device.deviceKey,
                                    )
                                    onMessage(
                                        "已删除「${device.displayName}」的专属档案，" +
                                            "之后按场景归类走",
                                    )
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    "删除档案",
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
        }
        config.bluetoothAssignments.isNotEmpty().takeIf { it }?.let {
            item { SectionLabel("已归类的蓝牙设备") }
            items(
                config.bluetoothAssignments.entries.toList(),
                key = { it.key },
            ) { (name, kind) ->
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            kind.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { viewModel.sceneUnassign(name) }) {
                        Text("取消归类")
                    }
                }
            }
        }
        item {
            HintText(
                "有线耳机自动算耳机场景，手机外放算音箱场景；" +
                    "蓝牙设备归类一次后按设备名记住（同名设备会共用归类）。" +
                    "专属档案优先于场景：给每副耳机各存一套 EQ/音量，" +
                    "连接自动套用、切走自动存回（需开自动切换）。" +
                    "EQ 曲线在播放页调音面板里调，调好后保存为场景/专属档案。",
            )
        }
    }
}

// 格式化

private fun formatMs(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L) / 1000L).toInt()
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

private fun formatDuration(ms: Long): String {
    val minutes = (ms.coerceAtLeast(0L) / 60_000L).toInt()
    return when {
        minutes >= 60 -> "${minutes / 60} 小时 ${minutes % 60} 分"
        minutes > 0 -> "$minutes 分钟"
        else -> "不到 1 分钟"
    }
}

private fun formatDay(dayStartMs: Long): String =
    SimpleDateFormat("M月d日 EEEE", Locale.CHINA).format(Date(dayStartMs))
