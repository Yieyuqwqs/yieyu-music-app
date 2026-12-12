package com.yieyu.music

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.util.LyricCalibration
import com.yieyu.core.player.LyricCalibrationStore
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.NowPlayingLyricStore
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.LocalYieYuTokens
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

@HiltViewModel
class LyricCalibrationViewModel @Inject constructor(
    private val player: MusicPlayer,
    private val lyricStore: NowPlayingLyricStore,
    private val calibrationStore: LyricCalibrationStore,
) : ViewModel() {

    val snapshot = lyricStore.snapshot
    val positionMs: StateFlow<Long> = player.positionMs
    val revision: StateFlow<Long> = calibrationStore.revision

    fun calibration(): LyricCalibration =
        calibrationStore.calibrationFor(snapshot.value.songKey)

    /** 拖动中 persist=false 实时预览，松手 persist=true 落盘 */
    fun setGlobalOffset(offsetMs: Long, persist: Boolean) {
        val key = snapshot.value.songKey ?: return
        calibrationStore.update(
            key,
            calibration().copy(globalOffsetMs = offsetMs),
            persist = persist,
        )
    }

    fun setLineOffset(index: Int, offsetMs: Long, persist: Boolean) {
        val key = snapshot.value.songKey ?: return
        val raw = snapshot.value.rawLyric
        val clamped = LyricCalibration.clampLineOffset(
            lyric = raw,
            index = index,
            desiredMs = offsetMs,
            globalOffsetMs = calibration().globalOffsetMs,
        )
        calibrationStore.update(
            key,
            calibration().withLineOffset(index, clamped, raw.lines.size),
            persist = persist,
        )
    }

    fun clearLine(index: Int) {
        val key = snapshot.value.songKey ?: return
        val raw = snapshot.value.rawLyric
        calibrationStore.update(
            key,
            calibration().withLineOffset(index, 0L, raw.lines.size),
        )
    }

    fun clearAll() {
        val key = snapshot.value.songKey ?: return
        calibrationStore.clear(key)
    }
}

/**
 * 歌词校准工具（APP内歌词 → 歌词校准小节）：
 * 整体偏移拖动 + 选中行逐行拖动，拖动即时作用到播放页/桌面歌词/
 * 推送（同一份歌词快照），松手落盘、每首歌独立保存。
 * 正数 = 歌词推迟（原歌词抢拍时往后拖），负数 = 提前。
 */
@Composable
fun LyricCalibrationSection(
    viewModel: LyricCalibrationViewModel = hiltViewModel(),
) {
    val snapshot by viewModel.snapshot.collectAsStateWithLifecycle()
    val positionState = viewModel.positionMs.collectAsStateWithLifecycle()
    // revision 变化即重读校准值（拖动预览也走这条）
    val revision by viewModel.revision.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current

    val song = snapshot.song
    val rawLines = snapshot.rawLyric.lines
    if (song == null) {
        SettingsNote("当前没有歌曲。播放一首歌后回来校准它的歌词时间。")
        return
    }
    SettingsInfoRow("当前歌曲", "${song.title} · ${song.artist}")
    if (rawLines.isEmpty()) {
        SettingsNote(
            when {
                snapshot.loading -> "歌词加载中，加载完就能校准。"
                snapshot.failed -> "歌词加载失败，校准不了（先在播放页重试歌词）。"
                else -> "这首歌没有歌词，无可校准。"
            },
        )
        return
    }

    val calibration = remember(revision, snapshot.songKey) { viewModel.calibration() }
    // 当前行（按校准后时间算，与播放页高亮一致）。
    // derivedStateOf：进度 4 次/秒跳动只在换行时才重组整节，不掉帧
    val activeIndex by remember(snapshot.lyric) {
        derivedStateOf {
            snapshot.lyric.lines.indexOfLast { it.timeMs <= positionState.value }
        }
    }
    var selectedIndex by remember(snapshot.songKey) {
        mutableIntStateOf(activeIndex.coerceAtLeast(0))
    }
    // 选中行跟随播放推进时不要抢用户正在调的行：只在未手动选过时跟随，
    // 用 key 变化重置；手动点选后 selectedIndex 不再被 active 覆盖
    var userPicked by remember(snapshot.songKey) { mutableStateOf(false) }
    LaunchedEffect(activeIndex) {
        if (!userPicked && activeIndex >= 0) selectedIndex = activeIndex
    }

    SettingsNote(
        "正数 = 歌词推迟出现（抢拍时往后拖），负数 = 提前。" +
            "拖动即时生效，松手保存；每首歌独立保存，播放页/桌面歌词/推送同步。",
    )

    Text(
        "整体偏移：${formatOffset(calibration.globalOffsetMs)}",
        style = MaterialTheme.typography.bodyMedium,
    )
    CapsuleSlider(
        value = calibration.globalOffsetMs.toFloat(),
        onValueChange = { viewModel.setGlobalOffset(it.toLong(), persist = false) },
        onValueChangeFinished = {
            viewModel.setGlobalOffset(calibration.globalOffsetMs, persist = true)
        },
        valueRange = -5_000f..5_000f,
    )
    Row {
        TextButton(onClick = {
            viewModel.setGlobalOffset(calibration.globalOffsetMs - 100L, persist = true)
        }) { Text("提前 0.1s") }
        TextButton(onClick = {
            viewModel.setGlobalOffset(calibration.globalOffsetMs + 100L, persist = true)
        }) { Text("推迟 0.1s") }
        TextButton(onClick = { viewModel.setGlobalOffset(0L, persist = true) }) {
            Text("整体归零")
        }
    }

    val safeSelected = selectedIndex.coerceIn(0, rawLines.lastIndex)
    val lineOffset = if (calibration.lineCount == rawLines.size) {
        calibration.lineOffsetsMs[safeSelected] ?: 0L
    } else {
        0L
    }
    Text(
        "逐行偏移（第 ${safeSelected + 1} 行）：${formatOffset(lineOffset)}",
        style = MaterialTheme.typography.bodyMedium,
    )
    Text(
        text = rawLines[safeSelected].text.ifBlank { "（空行）" },
        style = MaterialTheme.typography.bodySmall,
        color = tokens.onBackgroundVariant,
        maxLines = 2,
    )
    CapsuleSlider(
        value = lineOffset.toFloat(),
        onValueChange = {
            viewModel.setLineOffset(safeSelected, it.toLong(), persist = false)
        },
        onValueChangeFinished = {
            viewModel.setLineOffset(safeSelected, lineOffset, persist = true)
        },
        valueRange = -3_000f..3_000f,
    )
    Row {
        TextButton(onClick = {
            viewModel.setLineOffset(safeSelected, lineOffset - 100L, persist = true)
        }) { Text("本行提前 0.1s") }
        TextButton(onClick = {
            viewModel.setLineOffset(safeSelected, lineOffset + 100L, persist = true)
        }) { Text("本行推迟 0.1s") }
        TextButton(onClick = { viewModel.clearLine(safeSelected) }) {
            Text("本行归零")
        }
    }
    SettingsNote("逐行拖动会被相邻行夹住，不会把行拖过头串序。点下面任意一行选中它。")

    val listState = rememberLazyListState()
    LaunchedEffect(activeIndex) {
        if (!userPicked && activeIndex >= 0) {
            // 当前行滚到列表上部附近，跟唱时不用手动找；
            // 用户手动选行后不再抢滚动
            listState.animateScrollToItem(activeIndex.coerceAtLeast(0))
        }
    }
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 320.dp),
    ) {
        // key+contentType：跟唱自动滚动时行组合按身份复用，不按位置重建
        itemsIndexed(
            rawLines,
            key = { index, line -> "$index|${line.timeMs}" },
            contentType = { _, _ -> "lyricLine" },
        ) { index, line ->
            val isActive = index == activeIndex
            val isSelected = index == safeSelected
            val offset = if (calibration.lineCount == rawLines.size) {
                calibration.lineOffsetsMs[index] ?: 0L
            } else {
                0L
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable {
                        selectedIndex = index
                        userPicked = true
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = formatTime(line.timeMs + calibration.globalOffsetMs + offset),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.onBackgroundVariant,
                )
                Text(
                    text = "  " + line.text.ifBlank { "（空行）" } +
                        if (offset != 0L) "  [${formatOffset(offset)}]" else "",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = if (isActive || isSelected) {
                        FontWeight.Bold
                    } else {
                        FontWeight.Normal
                    },
                    color = when {
                        isActive -> MaterialTheme.colorScheme.primary
                        isSelected -> tokens.onBackground
                        else -> tokens.onBackgroundVariant
                    },
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    if (!calibration.isIdentity) {
        TextButton(onClick = { viewModel.clearAll() }) {
            Text("清除这首歌的全部校准")
        }
    }
}

private fun formatOffset(offsetMs: Long): String {
    val sign = if (offsetMs > 0) "+" else ""
    return "$sign${offsetMs} ms"
}

private fun formatTime(timeMs: Long): String {
    val totalSec = (timeMs.coerceAtLeast(0L) / 1000L)
    return "%02d:%02d".format(totalSec / 60, totalSec % 60)
}
