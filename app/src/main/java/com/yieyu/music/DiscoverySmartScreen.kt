package com.yieyu.music

import android.Manifest
import android.app.DatePickerDialog
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongHealth
import com.yieyu.core.domain.model.TimeCapsule
import com.yieyu.core.ui.rememberRetainedLazyListState
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * C 线「发现与歌单智能」大板块：六个小板块点进各自子页，
 * 不把六个功能塞进一页。能力边界在每个子页如实标注。
 */
private enum class DiscoverySection(val title: String, val subtitle: String) {
    LYRIC("歌词搜歌", "输入一句歌词，跨平台搜并逐首校验歌词"),
    DEAD("失效检测替换", "批量探活收藏/歌单，疑似失效给换源候选"),
    PACE("BPM 配速歌单", "按跑步步频从已分析歌曲组单"),
    CAPSULE("时间胶囊歌单", "封存歌单到未来日期，到期前不可见"),
    RECOGNIZE("听歌识曲", "麦克风录一段，只匹配本地/已下载曲库"),
    RADIO("智能续播电台", "队列播完按当前歌风格自动续相似曲"),
}

@Composable
internal fun DiscoverySmartPage(
    onMessage: (String) -> Unit,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
    viewModel: DiscoverySmartViewModel = hiltViewModel(),
) {
    var section by rememberSaveable { mutableStateOf<DiscoverySection?>(null) }
    val current = section
    if (current == null) {
        LazyColumn(
            state = rememberRetainedLazyListState("discovery:home"),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Text(
                    "发现与歌单智能",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "每个工具只用真实数据：搜不到、没分析、没依据时如实说，不编结果。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
            }
            items(DiscoverySection.entries, key = { it.name }) { item ->
                Surface(
                    onClick = { section = item },
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                        Text(item.title, style = MaterialTheme.typography.titleSmall)
                        Text(
                            item.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        return
    }
    BackHandler { section = null }
    Column(Modifier.fillMaxSize()) {
        SimpleTopBar(title = current.title, onBack = { section = null })
        when (current) {
            DiscoverySection.LYRIC ->
                LyricSearchSection(viewModel, onOpenArtist, onOpenAlbum)
            DiscoverySection.DEAD ->
                DeadSongSection(viewModel, onMessage, onOpenArtist, onOpenAlbum)
            DiscoverySection.PACE ->
                PaceSection(viewModel, onMessage, onOpenArtist, onOpenAlbum)
            DiscoverySection.CAPSULE ->
                CapsuleSection(viewModel, onMessage, onOpenArtist, onOpenAlbum)
            DiscoverySection.RECOGNIZE ->
                RecognizeSection(viewModel, onMessage)
            DiscoverySection.RADIO ->
                RadioSection(viewModel, onMessage, onOpenArtist, onOpenAlbum)
        }
    }
}

@Composable
private fun SectionHint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
    )
}

// ---------------------------------------------------------------------------
// 歌词搜歌
// ---------------------------------------------------------------------------

@Composable
private fun LyricSearchSection(
    viewModel: DiscoverySmartViewModel,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
) {
    val state by viewModel.lyricState.collectAsStateWithLifecycle()
    var fragment by rememberSaveable { mutableStateOf("") }
    val result = state.result
    LazyColumn(
        state = rememberRetainedLazyListState("discovery:lyric"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        item {
            SectionHint(
                "输入一句记得的歌词（4–60 字）。网易云走真歌词搜索；" +
                    "其余平台用关键词搜索后逐首取歌词校验片段，" +
                    "校验通过的标「已校验」并附命中行，取不到歌词的单独标「未校验」。" +
                    "番茄无搜索接口，不参与。",
            )
            OutlinedTextField(
                value = fragment,
                onValueChange = { fragment = it },
                label = { Text("歌词片段") },
                placeholder = { Text("比如一整句副歌") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = false,
                maxLines = 3,
            )
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { viewModel.searchByLyric(fragment) },
                enabled = !state.searching && fragment.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (state.searching) "跨平台搜索并校验歌词中…" else "搜歌词")
            }
            if (state.searching) {
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                    Text(
                        "正在搜各平台并逐首核对歌词…",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            state.error?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, color = MaterialTheme.colorScheme.error)
            }
            if (result != null) {
                Spacer(Modifier.height(8.dp))
                SectionHint(
                    "已搜：${result.searchedPlatforms.joinToString("、") { it.label }}" +
                        if (result.failedPlatforms.isNotEmpty()) {
                            "；失败：${result.failedPlatforms.joinToString("、") { it.label }}"
                        } else {
                            ""
                        },
                )
                if (result.verified.isEmpty() && result.unverified.isEmpty()) {
                    Text(
                        "没有找到歌词里含这句的歌。换一句更完整的歌词，或检查有没有记错字。",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
                if (result.verified.isNotEmpty()) {
                    Text(
                        "已校验命中 · ${result.verified.size} 首",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(vertical = 6.dp),
                    )
                }
            }
        }
        if (result != null) {
            val verifiedSongs = result.verified.map { it.song }
            itemsIndexed(
                result.verified,
                key = { index, hit -> "lyric-v:${hit.song.identityKey()}#$index" },
            ) { _, hit ->
                Column {
                    SongLine(
                        song = hit.song,
                        onClick = { viewModel.playFrom(verifiedSongs, hit.song) },
                        modifier = Modifier.padding(vertical = 3.dp),
                        onOpenArtist = onOpenArtist,
                        onOpenAlbum = onOpenAlbum,
                    )
                    Text(
                        "来源 ${hit.sourceLabel} · 已校验 · 命中行「${hit.matchedLine}」",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 12.dp, bottom = 4.dp),
                    )
                }
            }
            if (result.unverified.isNotEmpty()) {
                item {
                    Text(
                        "未校验 · ${result.unverified.size} 首（平台无歌词或取词失败，" +
                            "只是关键词搜到，不保证歌词里有这句）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(vertical = 6.dp),
                    )
                }
                val unverifiedSongs = result.unverified.map { it.song }
                itemsIndexed(
                    result.unverified,
                    key = { index, hit -> "lyric-u:${hit.song.identityKey()}#$index" },
                ) { _, hit ->
                    Column {
                        SongLine(
                            song = hit.song,
                            onClick = { viewModel.playFrom(unverifiedSongs, hit.song) },
                            modifier = Modifier.padding(vertical = 3.dp),
                            onOpenArtist = onOpenArtist,
                            onOpenAlbum = onOpenAlbum,
                        )
                        Text(
                            "来源 ${hit.sourceLabel} · 未校验",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 12.dp, bottom = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 失效检测替换
// ---------------------------------------------------------------------------

@Composable
private fun DeadSongSection(
    viewModel: DiscoverySmartViewModel,
    onMessage: (String) -> Unit,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
) {
    val library by viewModel.librarySnapshot.collectAsStateWithLifecycle()
    val state by viewModel.deadState.collectAsStateWithLifecycle()
    var scopeKey by rememberSaveable { mutableStateOf("favorites") }
    var confirmReplace by remember {
        mutableStateOf<Pair<DeadSongItem, com.yieyu.core.domain.util.CrossSourceCandidate>?>(null)
    }
    val scopes = remember(library) {
        buildList {
            add(Triple("favorites", "收藏", library.favorites))
            add(
                Triple(
                    "all",
                    "全部歌单",
                    library.playlists.flatMap { it.songs }
                        .distinctBy { it.source.name to it.id },
                ),
            )
            library.playlists.forEach { playlist ->
                add(Triple("playlist:" + playlist.id, playlist.name, playlist.songs))
            }
        }
    }
    val selected = scopes.firstOrNull { it.first == scopeKey } ?: scopes.first()

    LazyColumn(
        state = rememberRetainedLazyListState("discovery:dead"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        item {
            SectionHint(
                "逐首走与真播放相同的解析链探活（不播放、不改数据）。" +
                    "解析失败标「疑似失效」——也可能是付费、地区、登录或网络原因，" +
                    "换源候选经同曲严格匹配，替换必须你逐首确认，不静默改。" +
                    "本地文件与番茄（播放时自动换源）跳过探活并标注。单次最多检测 200 首。",
            )
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 6.dp),
            ) {
                items(scopes, key = { it.first }) { scope ->
                    val isSelected = scope.first == selected.first
                    Surface(
                        onClick = { scopeKey = scope.first },
                        shape = RoundedCornerShape(50),
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.84f)
                        },
                    ) {
                        Text(
                            "${scope.second} · ${scope.third.size}",
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        )
                    }
                }
            }
            if (state.scanning) {
                LinearProgressIndicator(
                    progress = {
                        if (state.total == 0) 0f
                        else state.done.toFloat() / state.total
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "正在检测「${state.scopeLabel}」${state.done}/${state.total}…",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(
                    onClick = viewModel::cancelDeadScan,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("取消检测") }
            } else {
                Button(
                    onClick = {
                        viewModel.scanDead(selected.second, selected.third)
                    },
                    enabled = selected.third.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (selected.third.isEmpty()) {
                            "这个范围里还没有歌"
                        } else {
                            "开始检测「${selected.second}」"
                        },
                    )
                }
            }
            state.message?.let {
                Spacer(Modifier.height(8.dp))
                SectionHint(it)
            }
        }
        itemsIndexed(
            state.items,
            key = { index, item -> "dead:${item.song.identityKey()}#$index" },
        ) { _, item ->
            Column(Modifier.padding(vertical = 3.dp)) {
                SongLine(
                    song = item.replacedBy ?: item.song,
                    onClick = {
                        val target = item.replacedBy ?: item.song
                        viewModel.playFrom(listOf(target), target)
                    },
                    onOpenArtist = onOpenArtist,
                    onOpenAlbum = onOpenAlbum,
                )
                val status = when {
                    item.replacedBy != null ->
                        "已替换为 ${item.replacedBy.source.label} 版本"
                    item.health == SongHealth.UNRESOLVABLE ->
                        "${item.health.label} · ${item.song.source.label}" +
                            (item.reason?.let { " · $it" } ?: "")
                    else -> "${item.health.label} · ${item.song.source.label}"
                }
                Text(
                    status,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (item.health == SongHealth.UNRESOLVABLE &&
                        item.replacedBy == null
                    ) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 12.dp, top = 2.dp),
                )
                if (item.health == SongHealth.UNRESOLVABLE &&
                    item.replacedBy == null
                ) {
                    when {
                        item.candidatesLoading -> Text(
                            "正在其他平台找同曲候选…",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(start = 12.dp),
                        )
                        item.candidates == null -> TextButton(
                            onClick = { viewModel.findReplacement(item) },
                        ) { Text("找同曲换源候选") }
                        item.candidates.isEmpty() -> Text(
                            "其他平台没找到同曲候选（同名异曲/版本不同不会硬凑）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 12.dp),
                        )
                        else -> item.candidates.forEach { candidate ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(start = 12.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "${candidate.song.title} · ${candidate.song.artist}",
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        "${candidate.song.source.label} · " +
                                            candidate.assessment.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(
                                    onClick = { confirmReplace = item to candidate },
                                ) { Text("替换") }
                            }
                        }
                    }
                }
            }
        }
    }

    confirmReplace?.let { (item, candidate) ->
        AlertDialog(
            onDismissRequest = { confirmReplace = null },
            title = { Text("确认替换？") },
            text = {
                Text(
                    "把收藏与全部歌单里的「${item.song.title}」" +
                        "（${item.song.source.label}）换成 ${candidate.song.source.label} 版本" +
                        "（${candidate.assessment.label}）。位置保持不变，" +
                        "最近播放是历史记录不会改。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onMessage(viewModel.confirmReplace(item, candidate))
                    confirmReplace = null
                }) { Text("确认替换") }
            },
            dismissButton = {
                TextButton(onClick = { confirmReplace = null }) { Text("取消") }
            },
        )
    }
}

// ---------------------------------------------------------------------------
// BPM 配速
// ---------------------------------------------------------------------------

@Composable
private fun PaceSection(
    viewModel: DiscoverySmartViewModel,
    onMessage: (String) -> Unit,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
) {
    val features by viewModel.features.collectAsStateWithLifecycle()
    val library by viewModel.librarySnapshot.collectAsStateWithLifecycle()
    var cadence by rememberSaveable { mutableIntStateOf(170) }
    var tolerance by rememberSaveable { mutableIntStateOf(6) }
    LaunchedEffect(Unit) { viewModel.refreshFeatures() }
    val result = remember(features, library, cadence, tolerance) {
        viewModel.pacePlaylist(cadence, tolerance)
    }
    LazyColumn(
        state = rememberRetainedLazyListState("discovery:pace"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        item {
            SectionHint(
                "只从资料库里 BPM 分析置信过线的歌里组单（播放时本地分析攒数据）。" +
                    "半拍匹配（歌曲 BPM 约为步频一半）会标注。没分析过的歌不硬塞。",
            )
            Text(
                "目标步频 $cadence 步/分",
                style = MaterialTheme.typography.titleSmall,
            )
            Slider(
                value = cadence.toFloat(),
                onValueChange = { cadence = it.roundToInt() },
                valueRange = 120f..200f,
                steps = 79,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(4, 6, 10).forEach { tol ->
                    Surface(
                        onClick = { tolerance = tol },
                        shape = RoundedCornerShape(50),
                        color = if (tolerance == tol) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.84f)
                        },
                    ) {
                        Text(
                            "容差 ±$tol",
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            when {
                features == null -> Text(
                    "正在读 BPM 分析缓存…",
                    style = MaterialTheme.typography.bodySmall,
                )
                result == null -> Unit
                result.poolCount == 0 -> Text(
                    "资料库还是空的：先收藏几首或建个歌单。",
                    style = MaterialTheme.typography.bodySmall,
                )
                else -> {
                    SectionHint(
                        "分析覆盖 ${result.analyzedCount}/${result.poolCount} 首" +
                            "（${result.coveragePercent}%）· " +
                            "步频 ${result.targetCadence}±${result.tolerance} 内 " +
                            "${result.tracks.size} 首。" +
                            if (result.analyzedCount == 0) {
                                "还没有分析数据：正常听歌时会自动分析，攒够再来组单。"
                            } else if (result.tracks.isEmpty()) {
                                "这个步频附近没有已分析的歌，调大容差或换个步频试试。"
                            } else {
                                ""
                            },
                    )
                    if (result.tracks.isNotEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    viewModel.playAll(result.tracks.map { it.song })
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("播放全部") }
                            OutlinedButton(
                                onClick = {
                                    onMessage(
                                        viewModel.saveAsPlaylist(
                                            "配速 ${result.targetCadence} 步/分",
                                            result.tracks.map { it.song },
                                        ),
                                    )
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("存为歌单") }
                        }
                    }
                }
            }
        }
        if (result != null) {
            val songs = result.tracks.map { it.song }
            itemsIndexed(
                result.tracks,
                key = { index, track -> "pace:${track.song.identityKey()}#$index" },
            ) { _, track ->
                Column {
                    SongLine(
                        song = track.song,
                        onClick = { viewModel.playFrom(songs, track.song) },
                        modifier = Modifier.padding(vertical = 3.dp),
                        onOpenArtist = onOpenArtist,
                        onOpenAlbum = onOpenAlbum,
                    )
                    Text(
                        track.reason,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 12.dp, bottom = 4.dp),
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 时间胶囊
// ---------------------------------------------------------------------------

@Composable
private fun CapsuleSection(
    viewModel: DiscoverySmartViewModel,
    onMessage: (String) -> Unit,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
) {
    val context = LocalContext.current
    val library by viewModel.librarySnapshot.collectAsStateWithLifecycle()
    val capsules by viewModel.capsules.collectAsStateWithLifecycle()
    var name by rememberSaveable { mutableStateOf("") }
    var note by rememberSaveable { mutableStateOf("") }
    var sourceKey by rememberSaveable { mutableStateOf("favorites") }
    var unlockAtMs by rememberSaveable {
        mutableLongStateOf(System.currentTimeMillis() + 30L * 24 * 60 * 60 * 1000)
    }
    var expandedId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteTarget by remember { mutableStateOf<TimeCapsule?>(null) }
    val now = System.currentTimeMillis()
    val due = capsules.filter { it.isUnlocked(now) }
    LaunchedEffect(capsules) { viewModel.markCapsulesNotified() }

    val notificationGranted = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        onMessage(
            if (granted) "通知已开启，胶囊到期会提醒你"
            else "通知没开启：到期时只能在 App 内看到提醒",
        )
    }

    val sources = remember(library) {
        buildList {
            add(Triple("favorites", "收藏", library.favorites))
            library.playlists.forEach { playlist ->
                add(Triple("playlist:" + playlist.id, playlist.name, playlist.songs))
            }
        }
    }
    val selectedSource = sources.firstOrNull { it.first == sourceKey }
        ?: sources.first()
    val dateFormat = remember {
        SimpleDateFormat("yyyy年M月d日", Locale.CHINA)
    }

    LazyColumn(
        state = rememberRetainedLazyListState("discovery:capsule"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        item {
            SectionHint(
                "把一个歌单封存到未来日期：到期前只看得到名字、首数和解锁日，" +
                    "歌曲不可见也不可播；到期解锁并提醒（非精确闹钟，" +
                    "到期后一小时窗口内通知）。这是仪式感不是保险箱：" +
                    "本机与备份里都是明文快照。胶囊随备份导出/覆盖恢复。",
            )
            if (due.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                ) {
                    Text(
                        "有 ${due.size} 只胶囊到期了，往下翻就能打开。",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            }
            if (!notificationGranted) {
                OutlinedButton(
                    onClick = {
                        notificationLauncher.launch(
                            Manifest.permission.POST_NOTIFICATIONS,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("开启通知（胶囊到期提醒）") }
                Spacer(Modifier.height(6.dp))
            }
            Text(
                "封存新胶囊",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("胶囊名字") },
                placeholder = { Text("比如：给明年夏天的我") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = note,
                onValueChange = { note = it },
                label = { Text("留一句话（可选，到期才看得到）") },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 2,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "封存哪份歌单",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 6.dp),
            ) {
                items(sources, key = { it.first }) { source ->
                    Surface(
                        onClick = { sourceKey = source.first },
                        shape = RoundedCornerShape(50),
                        color = if (source.first == selectedSource.first) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.84f)
                        },
                    ) {
                        Text(
                            "${source.second} · ${source.third.size}",
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        )
                    }
                }
            }
            OutlinedButton(
                onClick = {
                    val calendar = Calendar.getInstance().apply {
                        timeInMillis = unlockAtMs
                    }
                    DatePickerDialog(
                        context,
                        { _, year, month, day ->
                            unlockAtMs = Calendar.getInstance().apply {
                                set(year, month, day, 9, 0, 0)
                                set(Calendar.MILLISECOND, 0)
                            }.timeInMillis
                        },
                        calendar.get(Calendar.YEAR),
                        calendar.get(Calendar.MONTH),
                        calendar.get(Calendar.DAY_OF_MONTH),
                    ).apply {
                        datePicker.minDate =
                            System.currentTimeMillis() + 24L * 60 * 60 * 1000
                    }.show()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("解锁日期：${dateFormat.format(Date(unlockAtMs))} 上午 9 点")
            }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    val message = viewModel.createCapsule(
                        name = name,
                        note = note,
                        songs = selectedSource.third,
                        unlockAtMs = unlockAtMs,
                    )
                    onMessage(message)
                    if (message.startsWith("已封存")) {
                        name = ""
                        note = ""
                    }
                },
                enabled = name.isNotBlank() && selectedSource.third.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (selectedSource.third.isEmpty()) {
                        "选的歌单是空的，没法封存"
                    } else {
                        "封存 ${selectedSource.third.size} 首"
                    },
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(
                "我的胶囊 · ${capsules.size}",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            if (capsules.isEmpty()) {
                SectionHint("还没有胶囊。封存一份歌单，给未来的自己留个惊喜。")
            }
        }
        items(capsules, key = { it.id }) { capsule ->
            val unlocked = capsule.isUnlocked(now)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
            ) {
                Column(Modifier.padding(14.dp)) {
                    Text(
                        capsule.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (unlocked) {
                            "已解锁 · ${capsule.songs.size} 首 · " +
                                dateFormat.format(Date(capsule.unlockAtMs)) + " 到期"
                        } else {
                            "封存中 · ${capsule.songs.size} 首 · " +
                                dateFormat.format(Date(capsule.unlockAtMs)) +
                                " 解锁（还差 ${capsule.daysRemaining(now)} 天）"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (unlocked && capsule.note.isNotBlank()) {
                        Text(
                            "「${capsule.note}」",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 8.dp),
                    ) {
                        if (unlocked) {
                            Button(onClick = {
                                viewModel.playCapsule(capsule)?.let(onMessage)
                            }) { Text("播放全部") }
                            OutlinedButton(onClick = {
                                expandedId =
                                    if (expandedId == capsule.id) null else capsule.id
                            }) {
                                Text(if (expandedId == capsule.id) "收起" else "看歌曲")
                            }
                            OutlinedButton(onClick = {
                                onMessage(
                                    viewModel.saveAsPlaylist(
                                        capsule.name, capsule.songs,
                                    ),
                                )
                            }) { Text("存为歌单") }
                        }
                        TextButton(onClick = { deleteTarget = capsule }) {
                            Text("删除")
                        }
                    }
                    if (unlocked && expandedId == capsule.id) {
                        capsule.songs.forEach { song ->
                            SongLine(
                                song = song,
                                onClick = {
                                    viewModel.playFrom(capsule.songs, song)
                                },
                                modifier = Modifier.padding(vertical = 3.dp),
                                onOpenArtist = onOpenArtist,
                                onOpenAlbum = onOpenAlbum,
                            )
                        }
                    }
                }
            }
        }
    }

    deleteTarget?.let { capsule ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除胶囊？") },
            text = {
                Text(
                    if (capsule.isUnlocked(System.currentTimeMillis())) {
                        "「${capsule.name}」会被删除，里面的歌曲快照一并消失" +
                            "（原歌单不受影响）。"
                    } else {
                        "「${capsule.name}」还没解锁，删除后封存的歌就找不回来了。"
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.removeCapsule(capsule)
                    onMessage("已删除胶囊「${capsule.name}」")
                    deleteTarget = null
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("取消") }
            },
        )
    }
}

// ---------------------------------------------------------------------------
// 本地识曲
// ---------------------------------------------------------------------------

@Composable
private fun RecognizeSection(
    viewModel: DiscoverySmartViewModel,
    onMessage: (String) -> Unit,
    localViewModel: LocalMusicViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val localState by localViewModel.state.collectAsStateWithLifecycle()
    val state by viewModel.recognitionState.collectAsStateWithLifecycle()
    var libraryCount by remember { mutableIntStateOf(-1) }
    LaunchedEffect(localState.songs) {
        libraryCount = withContext(Dispatchers.IO) {
            viewModel.recognitionLibraryCount(localState.songs)
        }
    }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            viewModel.startRecognition(localState.songs)
        } else {
            onMessage("没拿到麦克风权限：识曲需要录一段声音，只在本机匹配不上传")
        }
    }
    fun startWithPermission() {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            viewModel.startRecognition(localState.songs)
        } else {
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    LazyColumn(
        state = rememberRetainedLazyListState("discovery:recognize"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        item {
            SectionHint(
                "识别范围如实说：只匹配本地扫描 + 已下载的曲库" +
                    (if (libraryCount >= 0) "（当前 $libraryCount 首）" else "") +
                    "，没有云端识别服务，不认全网歌曲。录音只在本机算指纹，" +
                    "不落盘、不上传。把手机靠近音源、在安静处录 10 秒；" +
                    "首次识别会逐首解码建指纹缓存，可能要等一会儿（进度可见）。" +
                    "单次最多匹配 ${LocalRecognition.MAX_LIBRARY} 首。",
            )
            when (val current = state) {
                RecognitionUiState.Idle -> Button(
                    onClick = { startWithPermission() },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("开始录音识别（10 秒）") }
                is RecognitionUiState.Recording -> {
                    Text(
                        "正在听…保持安静，靠近音源",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { (current.level * 4f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = viewModel::cancelRecognition,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("取消") }
                }
                is RecognitionUiState.Matching -> {
                    Text(
                        "正在与本地库匹配 ${current.done}/${current.total}…" +
                            "（首次建指纹缓存较慢，之后会快很多）",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = {
                            if (current.total == 0) 0f
                            else current.done.toFloat() / current.total
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = viewModel::cancelRecognition,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("取消") }
                }
                is RecognitionUiState.Failed -> {
                    Text(current.message, color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = { startWithPermission() },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("再试一次") }
                }
                is RecognitionUiState.Done -> {
                    val outcome = current.outcome
                    val recognized = outcome.candidates.filter { it.recognized }
                    SectionHint(
                        "匹配了 ${outcome.matchedCount} 首" +
                            (if (outcome.libraryCount > outcome.matchedCount +
                                    outcome.failedCount
                            ) {
                                "（本地库共 ${outcome.libraryCount} 首，" +
                                    "本次上限 ${LocalRecognition.MAX_LIBRARY} 首）"
                            } else {
                                ""
                            }) +
                            if (outcome.failedCount > 0) {
                                "；${outcome.failedCount} 首解码失败/太短没能建指纹"
                            } else {
                                ""
                            },
                    )
                    if (recognized.isEmpty()) {
                        Text(
                            "没认出来：这首歌可能不在本地库里，或录音太吵/太远。" +
                                "下面是最接近的候选（相似度未达识别阈值，仅供参考）。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = { startWithPermission() },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("再录一次") }
                }
            }
        }
        val done = state as? RecognitionUiState.Done
        if (done != null) {
            val candidateSongs = done.outcome.candidates.map { it.entry.song }
            itemsIndexed(
                done.outcome.candidates,
                key = { index, candidate -> "rec:${candidate.entry.key}#$index" },
            ) { _, candidate ->
                Column {
                    SongLine(
                        song = candidate.entry.song,
                        onClick = {
                            viewModel.playFrom(candidateSongs, candidate.entry.song)
                        },
                        modifier = Modifier.padding(vertical = 3.dp),
                    )
                    Text(
                        (if (candidate.recognized) "识别到" else "最接近（未达阈值）") +
                            " · ${candidate.entry.sourceLabel}" +
                            " · 相似度 ${(candidate.similarity * 100).roundToInt()}%" +
                            " · 片段约在原曲 ${candidate.offsetSeconds.roundToInt()} 秒处",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (candidate.recognized) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(start = 12.dp, bottom = 4.dp),
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 智能续播
// ---------------------------------------------------------------------------

@Composable
private fun RadioSection(
    viewModel: DiscoverySmartViewModel,
    onMessage: (String) -> Unit,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
) {
    val enabled by viewModel.radioEnabled.collectAsStateWithLifecycle()
    val lastExtension by viewModel.radioLastExtension.collectAsStateWithLifecycle()
    val preview by viewModel.radioPreview.collectAsStateWithLifecycle()
    val playback by viewModel.playbackState.collectAsStateWithLifecycle()
    LaunchedEffect(playback.currentSong?.identityKey()) {
        viewModel.refreshRadioPreview()
    }
    LazyColumn(
        state = rememberRetainedLazyListState("discovery:radio"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        item {
            SectionHint(
                "列表循环播到队列最后一首时，按它的风格（同歌手 / BPM / 调性 / " +
                    "能量，本地分析数据）从你的资料库挑相似曲追加队尾。" +
                    "单曲循环/随机模式不自动触发；没有真实依据就不续，" +
                    "不拿随机歌冒充相似。只用本地库，不联网推荐。",
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "智能续播电台",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        if (enabled) "开：队列播完自动续相似曲"
                        else "关：队列照常循环",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = enabled,
                    onCheckedChange = { viewModel.setRadioEnabled(it) },
                )
            }
            val seed = playback.currentSong
            if (seed == null) {
                SectionHint("当前没有在播的歌：先播一首，这里会按它的风格预览续播候选。")
            } else {
                Text(
                    "当前歌「${seed.title}」· ${seed.artist}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                preview?.let { result ->
                    SectionHint(
                        if (result.seedAnalyzed) {
                            "种子歌已有 BPM/调性/能量分析；候选池分析覆盖 " +
                                "${result.analyzedCount}/${result.poolCount} 首。"
                        } else {
                            "种子歌还没分析数据（听一会儿会自动分析），" +
                                "现在只能靠同歌手匹配；候选池分析覆盖 " +
                                "${result.analyzedCount}/${result.poolCount} 首。"
                        },
                    )
                    if (result.tracks.isEmpty()) {
                        SectionHint(
                            "没有找到有依据的相似曲：资料库里同歌手太少或分析数据太薄。" +
                                "多听一会儿攒分析，或收藏更多同风格的歌。",
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { viewModel.extendRadioNow(onMessage) },
                        modifier = Modifier.weight(1f),
                    ) { Text("立即续播一批") }
                    OutlinedButton(
                        onClick = viewModel::refreshRadioPreview,
                        modifier = Modifier.weight(1f),
                    ) { Text("刷新预览") }
                }
                if (preview != null && preview.tracks.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "续播预览（依据逐首标注）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        val previewTracks = preview?.tracks.orEmpty()
        if (previewTracks.isNotEmpty()) {
            val songs = previewTracks.map { it.song }
            itemsIndexed(
                previewTracks,
                key = { index, track -> "radio-p:${track.song.identityKey()}#$index" },
            ) { _, track ->
                Column {
                    SongLine(
                        song = track.song,
                        onClick = { viewModel.playFrom(songs, track.song) },
                        modifier = Modifier.padding(vertical = 3.dp),
                        onOpenArtist = onOpenArtist,
                        onOpenAlbum = onOpenAlbum,
                    )
                    Text(
                        "${track.reason} · 相似度 ${(track.score * 100).roundToInt()}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 12.dp, bottom = 4.dp),
                    )
                }
            }
        }
        lastExtension?.let { extension ->
            item {
                Spacer(Modifier.height(12.dp))
                Text(
                    "最近一次续播（${if (extension.automatic) "自动" else "手动"} · " +
                        "按「${extension.seedTitle}」）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            itemsIndexed(
                extension.tracks,
                key = { index, track -> "radio-last:${track.song.identityKey()}#$index" },
            ) { _, track ->
                Column {
                    SongLine(
                        song = track.song,
                        onClick = {
                            viewModel.playFrom(
                                extension.tracks.map { it.song }, track.song,
                            )
                        },
                        modifier = Modifier.padding(vertical = 3.dp),
                        onOpenArtist = onOpenArtist,
                        onOpenAlbum = onOpenAlbum,
                    )
                    Text(
                        track.reason,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 12.dp, bottom = 4.dp),
                    )
                }
            }
        }
    }
}
