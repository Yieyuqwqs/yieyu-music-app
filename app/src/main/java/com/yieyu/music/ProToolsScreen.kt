package com.yieyu.music

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.ShowChart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.util.TunerLogic
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.player.DjDeck
import com.yieyu.core.player.DjDeckState
import com.yieyu.core.ui.CoverImage
import com.yieyu.core.ui.rememberRetainedLazyListState
import kotlin.math.abs
import kotlin.math.roundToInt

/** 专业工具大板块：歌词情绪曲线 / DJ 双碟混音台 / 调音器+节拍器 /频谱相位分析仪。入口在资料库「资料库工具」，
 * 大板块进来再分小板块。8D 旋转在播放页「更多 > 音效」里（音效板块入口）。 */

private enum class ProToolPage(val title: String) {
    HOME("专业工具"),
    EMOTION("歌词情绪曲线"),
    DJ("DJ 双碟混音台"),
    TUNER("调音器 + 节拍器"),
    ANALYZER("频谱 / 相位分析仪"),
}

@Composable
internal fun ProToolsHost(
    onMessage: (String) -> Unit,
    viewModel: ProToolsViewModel = hiltViewModel(),
) {
    var pageName by rememberSaveable { mutableStateOf(ProToolPage.HOME.name) }
    val page = ProToolPage.entries.firstOrNull { it.name == pageName }
        ?: ProToolPage.HOME
    if (page != ProToolPage.HOME) {
        BackHandler { pageName = ProToolPage.HOME.name }
        Column(Modifier.fillMaxSize()) {
            SimpleTopBar(title = page.title, onBack = { pageName = ProToolPage.HOME.name })
            when (page) {
                ProToolPage.EMOTION -> EmotionPage(viewModel)
                ProToolPage.DJ -> DjPage(viewModel, onMessage)
                ProToolPage.TUNER -> TunerPage(viewModel)
                ProToolPage.ANALYZER -> AnalyzerPage(viewModel)
                ProToolPage.HOME -> Unit
            }
        }
        return
    }
    LazyColumn(
        state = rememberRetainedLazyListState("library:protools"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item {
            Text(
                "本地分析、真混音、真发声——数据不足就如实说，不糊弄。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }
        item {
            ProToolCard(
                Icons.Filled.ShowChart, "歌词情绪曲线",
                "整首情绪走势与高潮段落，点曲线跳播",
            ) { pageName = ProToolPage.EMOTION.name }
        }
        item {
            ProToolCard(
                Icons.Filled.GraphicEq, "DJ 双碟混音台",
                "双 deck 选歌、交叉推子、BPM 对齐",
            ) { pageName = ProToolPage.DJ.name }
        }
        item {
            ProToolCard(
                Icons.Filled.Mic, "调音器 + 节拍器",
                "麦克风测音高调弦，节拍器真发声",
            ) { pageName = ProToolPage.TUNER.name }
        }
        item {
            ProToolCard(
                Icons.Filled.Analytics, "频谱 / 相位分析仪",
                "实时频谱、相关系数、李萨如、声道电平",
            ) { pageName = ProToolPage.ANALYZER.name }
        }
        item {
            Text(
                "8D 旋转在播放页「更多 > 音效」里，和环绕放一起。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
            )
        }
    }
}

@Composable
private fun ProToolCard(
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
            Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                icon, contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp),
            )
            Spacer(Modifier.width(14.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium)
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
private fun SectionCard(content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Column(Modifier.padding(16.dp)) { content() }
    }
}

private fun formatMs(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

// ---------------------------------------------------------------- 情绪曲线

@Composable
private fun EmotionPage(viewModel: ProToolsViewModel) {
    val emotion by viewModel.emotion.collectAsStateWithLifecycle()
    val position by viewModel.positionMs.collectAsStateWithLifecycle()
    val song = emotion.song
    LazyColumn(
        state = rememberRetainedLazyListState("library:protools:emotion"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item {
            SectionCard {
                (song == null).takeIf { it }?.let {
                    Text("先播一首歌，这里会画它整首的情绪走势。")
                }
                song?.let { song ->
                    Text(
                        song.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        song.artist + " · " + formatMs(emotion.durationMs) +
                            (emotion.bpm?.let { " · ${it.roundToInt()} BPM" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        val inputs = emotion.inputs
        val curve = emotion.curve
        inputs?.takeIf { song != null }?.let { inputs ->
            item {
                SectionCard {
                    when {
                        emotion.nativeUnavailable -> Text(
                            "情绪融合内核不可用（so 未加载），曲线暂时画不了，不拿假曲线糊过去。",
                        )
                        emotion.lyricLoading -> Text("歌词拉取中…")
                        inputs.lyricCoverage <= 0f -> Text(
                            listOf(
                                "这首歌没有歌词，情绪曲线需要歌词关键词，暂时画不了。",
                                "这首歌歌词没拉到，情绪曲线需要歌词关键词，暂时画不了。",
                            )[emotion.lyricFailed.asBit()],
                        )
                        curve != null -> {
                            EmotionCurveCanvas(
                                intensity = curve.intensity,
                                mood = curve.mood,
                                climaxPeaks = curve.climaxes.map { it.peakSegment },
                                progress = emotion.durationMs
                                    .takeIf { it > 0 }
                                    ?.let { position.toFloat() / it } ?: 0f,
                                onTapFraction = { fraction ->
                                    viewModel.seekTo(
                                        (fraction * emotion.durationMs).toLong(),
                                    )
                                },
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "上层曲线是情绪强度，下层色彩是效价（暖=明亮，冷=低沉）。" +
                                    "点曲线任意位置跳播。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                "歌词覆盖 ${(inputs.lyricCoverage * 100).roundToInt()}% · " +
                                    "音频能量覆盖 ${(curve.energyCoverage * 100).roundToInt()}%" +
                                    "（没播到的段只按歌词估，播一遍更准）"
                                        .takeIf { curve.energyCoverage < 1f }
                                        .orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            curve?.takeIf { it.climaxes.isNotEmpty() }?.let { curve ->
                item {
                    Text(
                        "高潮段落",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 20.dp, top = 10.dp, bottom = 2.dp),
                    )
                }
                items(curve.climaxes, key = { it.startSegment }) { climax ->
                    val startSegment = inputs.segments.getOrNull(climax.startSegment)
                    val endSegment = inputs.segments.getOrNull(climax.endSegment)
                    val peakSegment = inputs.segments.getOrNull(climax.peakSegment)
                    SectionCard {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    formatMs(startSegment?.startMs ?: 0) + " – " +
                                        formatMs(endSegment?.endMs ?: 0),
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                peakSegment?.lyricSample?.let { sample ->
                                    Text(
                                        "「$sample」",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    viewModel.seekTo(peakSegment?.startMs ?: 0L)
                                },
                            ) {
                                Text("跳到高潮")
                            }
                        }
                    }
                }
            }
            (curve != null && curve.climaxes.isEmpty() &&
                inputs.lyricCoverage > 0f).takeIf { it }?.let {
                item {
                    SectionCard {
                        Text(
                            "这首歌情绪比较平稳，没有明显高潮段——如实说，不硬凑。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmotionCurveCanvas(
    intensity: FloatArray,
    mood: FloatArray,
    climaxPeaks: List<Int>,
    progress: Float,
    onTapFraction: (Float) -> Unit,
) {
    val primary = MaterialTheme.colorScheme.primary
    val warm = Color(0xFFFF9E57)
    val cold = Color(0xFF5B8DEF)
    val grid = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f)
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(180.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    (size.width > 0).takeIf { it }?.let {
                        onTapFraction((offset.x / size.width).coerceIn(0f, 1f))
                    }
                }
            },
    ) {
        if (intensity.size < 2) return@Canvas
        val width = size.width
        val height = size.height
        // 网格：强度 0.5 参考线
        drawLine(grid, Offset(0f, height * 0.5f), Offset(width, height * 0.5f), 1f)
        fun point(index: Int, value: Float): Offset {
            val x = width * index / (intensity.size - 1)
            val y = height * (1f - value.coerceIn(0f, 1f) * 0.92f) - height * 0.04f
            return Offset(x, y)
        }
        // 效价色带：每段一条竖线，暖明亮冷低沉，高度随强度
        for (i in intensity.indices) {
            val x = width * i / (intensity.size - 1)
            val color = listOf(cold, warm)[
                (mood.getOrElse(i) { 0f } >= 0f).asBit()
            ]
            val alpha = 0.10f + 0.25f * abs(mood.getOrElse(i) { 0f })
            drawLine(
                color.copy(alpha = alpha),
                Offset(x, height),
                point(i, intensity[i]),
                strokeWidth = width / intensity.size * 0.9f,
            )
        }
        // 强度曲线：首点落笔，其余连线
        val path = Path()
        intensity.indices.forEach { i ->
            val p = point(i, intensity[i])
            listOf(
                { path.lineTo(p.x, p.y) },
                { path.moveTo(p.x, p.y) },
            )[(i == 0).asBit()]()
        }
        drawPath(path, primary, style = Stroke(width = 3f))
        // 高潮峰值点：只画落在曲线范围内的峰
        climaxPeaks.filter { it in intensity.indices }.forEach { peak ->
            drawCircle(warm, radius = 7f, center = point(peak, intensity[peak]))
            drawCircle(Color.White, radius = 3f, center = point(peak, intensity[peak]))
        }
        // 当前进度
        val progressX = width * progress.coerceIn(0f, 1f)
        drawLine(
            primary.copy(alpha = 0.7f),
            Offset(progressX, 0f),
            Offset(progressX, height),
            strokeWidth = 2f,
        )
    }
}

// ---------------------------------------------------------------- DJ 双碟

@Composable
private fun DjPage(viewModel: ProToolsViewModel, onMessage: (String) -> Unit) {
    val dj by viewModel.djState.collectAsStateWithLifecycle()
    val library by viewModel.librarySnapshot.collectAsStateWithLifecycle()
    var pickingDeck by rememberSaveable { mutableStateOf<String?>(null) }
    val pool = remember(library) { viewModel.pool() }

    LazyColumn(
        state = rememberRetainedLazyListState("library:protools:dj"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item {
            DjDeckCard(
                label = "Deck A",
                state = dj.deckA,
                onPick = { pickingDeck = DjDeck.A.name },
                onToggle = { viewModel.djToggle(DjDeck.A) },
                onSeek = { viewModel.djSeek(DjDeck.A, it) },
                onVolume = { viewModel.djSetVolume(DjDeck.A, it) },
                onTempo = { viewModel.djSetTempo(DjDeck.A, it) },
                onSync = { onMessage(viewModel.djSync(DjDeck.A)) },
            )
        }
        item {
            SectionCard {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("A", style = MaterialTheme.typography.labelMedium)
                    Text(
                        "交叉推子（等功率）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text("B", style = MaterialTheme.typography.labelMedium)
                }
                Slider(
                    value = dj.crossfader,
                    onValueChange = { viewModel.djSetCrossfader(it) },
                    valueRange = -1f..1f,
                )
                val delta = dj.bpmDelta
                Text(
                    when {
                        delta == null -> "BPM 差：等两碟都测出 BPM 后显示"
                        abs(delta) < 0.5f -> "BPM 已对齐（差 ${"%.1f".format(delta)}）"
                        else -> "BPM 差（B-A）：${"%+.1f".format(delta)}，用 tempo 推子或同步对齐"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { viewModel.djPauseBoth() }) {
                        Text("双碟暂停")
                    }
                    OutlinedButton(onClick = { viewModel.djStopAll() }) {
                        Text("退出 DJ 台")
                    }
                }
                Text(
                    "真混音：两碟同时出声，推子按等功率律分配。同步只对齐 BPM，" +
                        "拍点相位靠耳朵微调（本地分析没有拍点相位，不假装锁相位）。" +
                        "DJ 台不进通知栏，主播放器重新播放时自动让路。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
        item {
            DjDeckCard(
                label = "Deck B",
                state = dj.deckB,
                onPick = { pickingDeck = DjDeck.B.name },
                onToggle = { viewModel.djToggle(DjDeck.B) },
                onSeek = { viewModel.djSeek(DjDeck.B, it) },
                onVolume = { viewModel.djSetVolume(DjDeck.B, it) },
                onTempo = { viewModel.djSetTempo(DjDeck.B, it) },
                onSync = { onMessage(viewModel.djSync(DjDeck.B)) },
            )
        }
    }

    val picking = pickingDeck?.let { name ->
        DjDeck.entries.firstOrNull { it.name == name }
    }
    picking?.let { picking ->
        AlertDialog(
            onDismissRequest = { pickingDeck = null },
            title = { Text("给 Deck ${picking.name} 选歌") },
            text = {
                pool.isEmpty().takeIf { it }?.let {
                    Text("资料库还是空的，先收藏或下载几首歌再来打碟。")
                }
                pool.isNotEmpty().takeIf { it }?.let {
                    LazyColumn(Modifier.height(360.dp)) {
                        items(pool, key = { it.identityKey() }) { song ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        viewModel.djLoad(picking, song)
                                        pickingDeck = null
                                    }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CoverImage(
                                    model = song.coverUrl,
                                    contentDescription = null,
                                    modifier = Modifier.size(40.dp),
                                )
                                Spacer(Modifier.width(10.dp))
                                Column {
                                    Text(
                                        song.title,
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
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pickingDeck = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun DjDeckCard(
    label: String,
    state: DjDeckState,
    onPick: () -> Unit,
    onToggle: () -> Unit,
    onSeek: (Long) -> Unit,
    onVolume: (Float) -> Unit,
    onTempo: (Float) -> Unit,
    onSync: () -> Unit,
) {
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                label,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.weight(1f))
            val bpm = state.effectiveBpm
            Text(
                when {
                    state.song == null -> "未选歌"
                    bpm != null -> "${"%.1f".format(bpm)} BPM" +
                        listOf("（实测）", "（缓存）")[state.bpmFromCache.asBit()]
                    state.isBuffering -> "加载中…"
                    else -> "BPM 分析中…"
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Spacer(Modifier.height(8.dp))
        val song = state.song
        (song == null).takeIf { it }?.let {
            Button(onClick = onPick, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.MusicNote, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("选歌上碟")
            }
        }
        song?.let { song ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                CoverImage(
                    model = song.coverUrl,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        song.artist,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onToggle) {
                    Icon(
                        listOf(Icons.Filled.PlayArrow, Icons.Filled.Pause)[
                            state.isPlaying.asBit()
                        ],
                        contentDescription = listOf("播放", "暂停")[
                            state.isPlaying.asBit()
                        ],
                    )
                }
                TextButton(onClick = onPick) { Text("换歌") }
            }
            state.error?.let { error ->
                Text(
                    error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            state.sourceSwitchNote?.let { note ->
                Text(
                    note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Slider(
                value = state.durationMs.takeIf { it > 0 }
                    ?.let { state.positionMs.toFloat() / it } ?: 0f,
                onValueChange = { fraction ->
                    state.durationMs.takeIf { it > 0 }
                        ?.let { onSeek((fraction * it).toLong()) }
                },
                valueRange = 0f..1f,
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    formatMs(state.positionMs),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    formatMs(state.durationMs),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "推子音量 ${(state.volume * 100).roundToInt()}%",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Slider(
            value = state.volume,
            onValueChange = onVolume,
            valueRange = 0f..1f,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Tempo ${"%+.1f".format(state.tempoPercent)}%",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { onTempo(0f) }) { Text("归零") }
            OutlinedButton(onClick = onSync) { Text("同步到另一碟") }
        }
        Slider(
            value = state.tempoPercent,
            onValueChange = onTempo,
            valueRange = -8f..8f,
        )
    }
}

// ---------------------------------------------------------------- 调音器+节拍器

@Composable
private fun TunerPage(viewModel: ProToolsViewModel) {
    val tuner by viewModel.tuner.collectAsStateWithLifecycle()
    val metronome by viewModel.metronome.collectAsStateWithLifecycle()
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        granted.takeIf { it }?.let { viewModel.startTuner() }
    }
    DisposableEffect(Unit) {
        onDispose {
            viewModel.stopTuner()
            viewModel.stopMetronome()
        }
    }
    LazyColumn(
        state = rememberRetainedLazyListState("library:protools:tuner"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item {
            Text(
                "调音器",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, top = 10.dp, bottom = 2.dp),
            )
        }
        item {
            SectionCard {
                val reading = tuner.reading
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        reading?.noteName ?: "—",
                        style = MaterialTheme.typography.displayMedium,
                        fontWeight = FontWeight.Bold,
                        color = when {
                            reading == null -> MaterialTheme.colorScheme.onSurfaceVariant
                            reading.inTune -> Color(0xFF2EAF5E)
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                    )
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            // 频率文案表：0 未开始 / 1 已开始没测到 / 2 测到频率
                            listOf(
                                "未开始",
                                "拨一下弦…",
                                "${"%.1f".format(tuner.hz)} Hz",
                            )[
                                (tuner.hz > 0f).asBit() * 2 +
                                    (tuner.hz <= 0f && tuner.running).asBit()
                            ],
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            reading?.let { shown ->
                                "${"%+.0f".format(shown.cents)} 音分" +
                                    // 音分提示表：0 偏低 / 1 偏高 / 2 已调准
                                    listOf(
                                        " · 偏低，紧一点",
                                        " · 偏高，松一点",
                                        " · 已调准",
                                    )[
                                        shown.inTune.asBit() * 2 +
                                            (!shown.inTune &&
                                                shown.cents > 0).asBit()
                                    ]
                            } ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                CentsGauge(cents = reading?.cents, inTune = reading?.inTune == true)
                Spacer(Modifier.height(10.dp))
                // 乐器选择
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TunerLogic.INSTRUMENTS.forEachIndexed { index, instrument ->
                        val selected = tuner.instrumentIndex == index
                        Surface(
                            onClick = { viewModel.setInstrument(index) },
                            shape = RoundedCornerShape(999.dp),
                            color = listOf(
                                MaterialTheme.colorScheme.surfaceVariant,
                                MaterialTheme.colorScheme.primary,
                            )[selected.asBit()],
                        ) {
                            Text(
                                instrument.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = listOf(
                                    MaterialTheme.colorScheme.onSurfaceVariant,
                                    MaterialTheme.colorScheme.onPrimary,
                                )[selected.asBit()],
                                modifier = Modifier.padding(
                                    horizontal = 12.dp, vertical = 7.dp,
                                ),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                // 弦目标：认出的弦高亮
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    tuner.instrument.strings.forEach { string ->
                        val active = tuner.nearestString == string && tuner.hz > 0f
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(
                                Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(
                                        listOf(
                                            MaterialTheme.colorScheme.surfaceVariant,
                                            MaterialTheme.colorScheme.primary,
                                        )[active.asBit()],
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    TunerLogic.noteName(string.midi),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = listOf(
                                        MaterialTheme.colorScheme.onSurfaceVariant,
                                        MaterialTheme.colorScheme.onPrimary,
                                    )[active.asBit()],
                                )
                            }
                            Text(
                                "${"%.0f".format(string.hz(tuner.a4Hz))}Hz",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    "A4 基准 ${tuner.a4Hz.roundToInt()} Hz",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = tuner.a4Hz,
                    onValueChange = { viewModel.setA4(it) },
                    valueRange = TunerLogic.A4_RANGE,
                )
                tuner.error?.let { error ->
                    Text(
                        error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Button(
                    onClick = {
                        // 调音动作表：0 申请权限 / 1 已授权开始 / 2 运行中停止
                        listOf(
                            { micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                            { viewModel.startTuner() },
                            { viewModel.stopTuner() },
                        )[
                            tuner.running.asBit() * 2 +
                                (!tuner.running &&
                                    viewModel.hasMicPermission()).asBit()
                        ]()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        listOf("开始调音（用麦克风）", "停止调音")[
                            tuner.running.asBit()
                        ],
                    )
                }
                Text(
                    "YIN 音高检测（C++ 内核），30–2000Hz，贝斯低音也测得到。" +
                        "录音只在本机测音高，不保存不上传。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
        item {
            Text(
                "节拍器",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, top = 10.dp, bottom = 2.dp),
            )
        }
        item {
            SectionCard {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            "${metronome.bpm.roundToInt()} BPM",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            TunerLogic.tempoMarking(metronome.bpm),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // 拍点闪烁
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (beat in 0 until metronome.beatsPerBar) {
                            val active = metronome.running &&
                                metronome.beatInBar == beat
                            Box(
                                Modifier
                                    .size(
                                        listOf(14.dp, 18.dp)[(beat == 0).asBit()],
                                    )
                                    .clip(CircleShape)
                                    .background(
                                        // 拍点颜色表：0 未激活 / 1 普通拍 / 2 重音拍
                                        listOf(
                                            MaterialTheme.colorScheme.surfaceVariant,
                                            MaterialTheme.colorScheme.primary,
                                            Color(0xFFFF9E57),
                                        )[
                                            active.asBit() +
                                                (active && beat == 0).asBit()
                                        ],
                                    ),
                            )
                        }
                    }
                }
                Slider(
                    value = metronome.bpm,
                    onValueChange = { viewModel.setMetronomeBpm(it) },
                    valueRange = 30f..300f,
                )
                // 点按测 BPM：连点满 3 下起实时把测得速度设进节拍器
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = { viewModel.tapTempo() },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            when (metronome.tapCount) {
                                0 -> "点按测 BPM"
                                1, 2 -> "跟着节拍点（已点 ${metronome.tapCount} 下）"
                                else -> "已点 ${metronome.tapCount} 下 · " +
                                    "${metronome.bpm.roundToInt()} BPM"
                            },
                        )
                    }
                    TextButton(
                        onClick = { viewModel.resetTapTempo() },
                        enabled = metronome.tapCount > 0,
                    ) {
                        Text("重测")
                    }
                }
                Text(
                    "跟着想测的节奏连点，满 3 下开始出数并直接设为节拍器速度；" +
                        "停 2 秒以上再点会自动重新测。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TunerLogic.TIME_SIGNATURES.forEach { signature ->
                        val selected = metronome.beatsPerBar == signature.beatsPerBar
                        Surface(
                            onClick = {
                                viewModel.setMetronomeBeats(signature.beatsPerBar)
                            },
                            shape = RoundedCornerShape(999.dp),
                            color = listOf(
                                MaterialTheme.colorScheme.surfaceVariant,
                                MaterialTheme.colorScheme.primary,
                            )[selected.asBit()],
                        ) {
                            Text(
                                signature.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = listOf(
                                    MaterialTheme.colorScheme.onSurfaceVariant,
                                    MaterialTheme.colorScheme.onPrimary,
                                )[selected.asBit()],
                                modifier = Modifier.padding(
                                    horizontal = 12.dp, vertical = 7.dp,
                                ),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "音量 ${(metronome.volume * 100).roundToInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = metronome.volume,
                    onValueChange = { viewModel.setMetronomeVolume(it) },
                    valueRange = 0f..1f,
                )
                metronome.error?.let { error ->
                    Text(
                        error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Button(
                    onClick = {
                        listOf(
                            { viewModel.startMetronome() },
                            { viewModel.stopMetronome() },
                        )[metronome.running.asBit()]()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(listOf("开始打拍子", "停止")[metronome.running.asBit()])
                }
                Text(
                    "样本级排程合成（C++ 内核），重音拍更高更响，改 BPM 不跳拍。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun CentsGauge(cents: Float?, inTune: Boolean) {
    val primary = MaterialTheme.colorScheme.primary
    val green = Color(0xFF2EAF5E)
    val grid = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    Canvas(Modifier.fillMaxWidth().height(36.dp)) {
        val centerX = size.width / 2f
        val midY = size.height / 2f
        drawLine(grid, Offset(0f, midY), Offset(size.width, midY), 2f)
        // 刻度：-50 -25 0 +25 +50 音分
        for (mark in listOf(-50f, -25f, 0f, 25f, 50f)) {
            val x = centerX + mark / 50f * (size.width / 2f - 8f)
            val tall = mark == 0f
            // 刻度表：下标 = 中心长刻度 asBit
            val halfHeight = listOf(8f, 14f)[tall.asBit()]
            drawLine(
                listOf(grid, green)[tall.asBit()],
                Offset(x, midY - halfHeight),
                Offset(x, midY + halfHeight),
                listOf(2f, 3f)[tall.asBit()],
            )
        }
        cents?.let { cents ->
            val x = centerX + (cents / 50f).coerceIn(-1f, 1f) *
                (size.width / 2f - 8f)
            drawCircle(
                listOf(primary, green)[inTune.asBit()],
                radius = 9f,
                center = Offset(x, midY),
            )
            drawCircle(Color.White, radius = 4f, center = Offset(x, midY))
        }
    }
}

// ---------------------------------------------------------------- 分析仪

@Composable
private fun AnalyzerPage(viewModel: ProToolsViewModel) {
    val snapshot by viewModel.analyzer.collectAsStateWithLifecycle()
    val spectrum by viewModel.spectrum.collectAsStateWithLifecycle()
    val playback by viewModel.playbackState.collectAsStateWithLifecycle()
    DisposableEffect(Unit) {
        viewModel.startAnalyzer()
        onDispose { viewModel.stopAnalyzer() }
    }
    LazyColumn(
        state = rememberRetainedLazyListState("library:protools:analyzer"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item {
            SectionCard {
                Text(
                    listOf(
                        "没在播放——播一首歌，这里实时显示频谱与相位。",
                        "正在分析：${playback.currentSong?.title ?: ""}",
                    )[playback.isPlaying.asBit()],
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                SpectrumBars(spectrum)
                Text(
                    "实时频谱（复用播放抽头 FFT，20fps）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            SectionCard {
                val snap = snapshot
                (snap == null).takeIf { it }?.let {
                    Text(
                        "相位数据等待中…（播放后约一帧就有）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                snap?.let { snap ->
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column {
                            AnalyzerMetric(
                                "相关系数",
                                listOf("—", "%+.2f".format(snap.correlation))[
                                    snap.valid.asBit()
                                ],
                            )
                            Text(
                                when {
                                    !snap.valid -> "静音段，无可测信号"
                                    snap.correlation < 0f ->
                                        "反相成分多，折叠单声道会抵消"
                                    snap.correlation > 0.9f -> "接近单声道，兼容性好"
                                    snap.correlation > 0.5f -> "立体声适中"
                                    else -> "声场很宽，注意单声道兼容"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(10.dp))
                            AnalyzerMetric(
                                "声像平衡",
                                listOf(
                                    "—",
                                    when {
                                        abs(snap.balance) < 0.05f -> "居中"
                                        snap.balance < 0 -> "偏左 ${(-snap.balance * 100).roundToInt()}%"
                                        else -> "偏右 ${(snap.balance * 100).roundToInt()}%"
                                    },
                                )[snap.valid.asBit()],
                            )
                            Spacer(Modifier.height(10.dp))
                            AnalyzerMetric(
                                "中/侧比",
                                listOf(
                                    "—",
                                    "${"%+.1f".format(snap.midSideDb)} dB",
                                )[snap.valid.asBit()],
                            )
                            Spacer(Modifier.height(10.dp))
                            AnalyzerMetric(
                                "波峰因数",
                                listOf(
                                    "—",
                                    "${"%.1f".format(snap.crestDb)} dB",
                                )[snap.valid.asBit()],
                            )
                        }
                        Goniometer(
                            points = snap.goniometer,
                            count = snap.points,
                            modifier = Modifier.size(150.dp),
                        )
                    }
                    Text(
                        "李萨如图：竖线=单声道，横线=反相，圆=宽立体声。相位看的是" +
                            "效果后输出，开 8D/环绕能看到声场动起来。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
        item {
            SectionCard {
                Text(
                    "声道电平",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                val snap = snapshot
                LevelMeter("L", snap?.rmsLDb ?: -120f, snap?.peakLDb ?: -120f)
                Spacer(Modifier.height(6.dp))
                LevelMeter("R", snap?.rmsRDb ?: -120f, snap?.peakRDb ?: -120f)
                Text(
                    "RMS 条 + 峰值刻度，dBFS。15fps 节流刷新，不抢播放帧率。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun AnalyzerMetric(label: String, value: String) {
    Column {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun SpectrumBars(bins: FloatArray) {
    val primary = MaterialTheme.colorScheme.primary
    Canvas(Modifier.fillMaxWidth().height(140.dp)) {
        if (bins.isEmpty()) return@Canvas
        val barCount = minOf(bins.size, 64)
        val barWidth = size.width / barCount
        for (i in 0 until barCount) {
            // 对数抽稀：低频段占更多柱子（听感均匀）
            val sourceIndex = (Math.pow(
                i.toDouble() / barCount,
                1.6,
            ) * (bins.size - 1)).toInt().coerceIn(0, bins.lastIndex)
            val value = bins[sourceIndex].coerceIn(0f, 1f)
            val barHeight = value * size.height
            drawRect(
                color = primary.copy(alpha = 0.35f + 0.65f * value),
                topLeft = Offset(i * barWidth + 1f, size.height - barHeight),
                size = androidx.compose.ui.geometry.Size(
                    (barWidth - 2f).coerceAtLeast(1f),
                    barHeight,
                ),
            )
        }
    }
}

@Composable
private fun Goniometer(points: FloatArray, count: Int, modifier: Modifier = Modifier) {
    val primary = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)
    Canvas(modifier) {
        val centerX = size.width / 2f
        val centerY = size.height / 2f
        val scale = minOf(size.width, size.height) / 2f * 0.95f
        drawCircle(grid, radius = scale, center = Offset(centerX, centerY), style = Stroke(1f))
        drawLine(grid, Offset(centerX, centerY - scale), Offset(centerX, centerY + scale), 1f)
        drawLine(grid, Offset(centerX - scale, centerY), Offset(centerX + scale, centerY), 1f)
        val usable = minOf(count, points.size / 2)
        for (i in 0 until usable) {
            val x = centerX + points[i * 2].coerceIn(-1f, 1f) * scale
            val y = centerY - points[i * 2 + 1].coerceIn(-1f, 1f) * scale
            drawCircle(primary.copy(alpha = 0.55f), radius = 2.2f, center = Offset(x, y))
        }
    }
}

@Composable
private fun LevelMeter(label: String, rmsDb: Float, peakDb: Float) {
    val primary = MaterialTheme.colorScheme.primary
    val peakColor = Color(0xFFFF9E57)
    val track = MaterialTheme.colorScheme.surfaceVariant
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.width(10.dp))
        Canvas(
            Modifier
                .weight(1f)
                .height(14.dp),
        ) {
            fun fraction(db: Float): Float =
                ((db + 60f) / 60f).coerceIn(0f, 1f)
            drawRect(track, size = size)
            drawRect(
                primary,
                size = androidx.compose.ui.geometry.Size(
                    size.width * fraction(rmsDb),
                    size.height,
                ),
            )
            val peakX = size.width * fraction(peakDb)
            drawLine(peakColor, Offset(peakX, 0f), Offset(peakX, size.height), 3f)
        }
        Spacer(Modifier.width(10.dp))
        Text(
            rmsDb.takeIf { it > -119f }
                ?.let { "${"%.0f".format(it)} dB" } ?: "—",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
