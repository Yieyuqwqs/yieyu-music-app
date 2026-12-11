package com.yieyu.feature.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.NoiseMixKind
import com.yieyu.core.domain.util.LyricCalibration
import com.yieyu.core.player.LyricCalibrationStore
import com.yieyu.core.player.NoiseMixController
import com.yieyu.core.player.NowPlayingLyricStore
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

/**
 * 播放页两个小节（与设置页同一份存储，不另开状态）：
 * - [LyricOffsetSection]（更多 > 显示）：当前歌歌词整体偏移快速 ± 微调，
 *   复用歌词校准存储（LyricCalibrationStore），即时生效、每首独立保存；
 *   逐行精细校准仍在设置页歌词校准工具。
 * - [NoiseMixSection]（更多 > 音效）：白/粉/棕/雨声合成底噪叠加，
 *   独立音量、开关持久化；音乐暂停时底噪自动淡出停写。
 */

@HiltViewModel
class LyricOffsetViewModel @Inject constructor(
    private val lyricStore: NowPlayingLyricStore,
    private val calibrationStore: LyricCalibrationStore,
) : ViewModel() {

    val snapshot = lyricStore.snapshot
    val revision: StateFlow<Long> = calibrationStore.revision

    fun calibration(): LyricCalibration =
        calibrationStore.calibrationFor(snapshot.value.songKey)

    /** 步进整体偏移并落盘；revision 变化让歌词快照即时重算 */
    fun step(deltaMs: Long) {
        val key = snapshot.value.songKey ?: return
        calibrationStore.update(key, calibration().steppedGlobalOffset(deltaMs))
    }

    /** 只归零整体偏移，逐行校准保留 */
    fun reset() {
        val key = snapshot.value.songKey ?: return
        calibrationStore.update(key, calibration().copy(globalOffsetMs = 0L))
    }
}

@Composable
internal fun LyricOffsetSection(
    viewModel: LyricOffsetViewModel = hiltViewModel(),
) {
    val snapshot by viewModel.snapshot.collectAsStateWithLifecycle()
    val revision by viewModel.revision.collectAsStateWithLifecycle()
    val labelStyle = MaterialTheme.typography.labelMedium
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val hintStyle = MaterialTheme.typography.bodySmall

    Column {
        Text(
            text = "歌词偏移微调",
            style = labelStyle,
            color = labelColor,
            modifier = Modifier.padding(start = 8.dp, top = 16.dp),
        )
        val song = snapshot.song
        when {
            song == null -> Text(
                text = "当前没有歌曲，播放后可微调这首歌的歌词偏移",
                style = hintStyle,
                color = labelColor,
                modifier = Modifier.padding(start = 8.dp, top = 6.dp),
            )
            snapshot.rawLyric.lines.isEmpty() -> Text(
                text = when {
                    snapshot.loading -> "歌词加载中，加载完就能微调"
                    snapshot.failed -> "歌词加载失败，先重试歌词再微调"
                    else -> "这首歌没有歌词，无可微调"
                },
                style = hintStyle,
                color = labelColor,
                modifier = Modifier.padding(start = 8.dp, top = 6.dp),
            )
            else -> {
                val calibration = remember(revision, snapshot.songKey) {
                    viewModel.calibration()
                }
                val offsetMs = calibration.globalOffsetMs
                Text(
                    text = "当前偏移 ${formatOffsetMs(offsetMs)}" +
                        "（正数推迟、负数提前；每首独立保存，逐行校准在设置页）",
                    style = hintStyle,
                    color = labelColor,
                    modifier = Modifier.padding(start = 8.dp, top = 6.dp),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(onClick = { viewModel.step(-500L) }) {
                        Text("-0.5s")
                    }
                    TextButton(onClick = { viewModel.step(-100L) }) {
                        Text("-0.1s")
                    }
                    Text(
                        text = formatOffsetMs(offsetMs),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(onClick = { viewModel.step(100L) }) {
                        Text("+0.1s")
                    }
                    TextButton(onClick = { viewModel.step(500L) }) {
                        Text("+0.5s")
                    }
                }
                TextButton(
                    onClick = { viewModel.reset() },
                    enabled = offsetMs != 0L,
                ) { Text("重置偏移") }
            }
        }
    }
}

private fun formatOffsetMs(offsetMs: Long): String {
    val sign = if (offsetMs > 0) "+" else ""
    return "$sign${offsetMs} ms"
}

@HiltViewModel
class NoiseMixViewModel @Inject constructor(
    private val controller: NoiseMixController,
) : ViewModel() {

    val settings = controller.settings

    fun setEnabled(enabled: Boolean) =
        controller.update { it.copy(enabled = enabled) }

    fun setKind(kind: NoiseMixKind) =
        controller.update { it.copy(kind = kind) }

    fun setVolume(volume: Float) =
        controller.update { it.copy(volume = volume) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NoiseMixSection(
    viewModel: NoiseMixViewModel = hiltViewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val labelStyle = MaterialTheme.typography.labelMedium
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val hintStyle = MaterialTheme.typography.bodySmall

    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, top = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "白噪音混音",
                style = labelStyle,
                color = labelColor,
                modifier = Modifier.weight(1f),
            )
            CapsuleSwitch(
                checked = settings.enabled,
                onCheckedChange = viewModel::setEnabled,
            )
        }
        Text(
            text = "播放音乐时叠加一层本地合成底噪（零素材文件）；" +
                "音乐暂停时自动淡出，雨声为合成近似不是录音",
            style = hintStyle,
            color = labelColor,
            modifier = Modifier.padding(start = 8.dp, top = 6.dp),
        )
        if (settings.enabled) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NoiseMixKind.entries.forEach { kind ->
                    CapsuleChip(
                        selected = settings.kind == kind,
                        onClick = { viewModel.setKind(kind) },
                        label = { Text(kind.label) },
                    )
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "底噪音量",
                    style = hintStyle,
                    color = labelColor,
                )
                Spacer(Modifier.width(8.dp))
                CapsuleSlider(
                    value = settings.volume,
                    onValueChange = viewModel::setVolume,
                    modifier = Modifier.weight(1f),
                    valueRange = 0f..1f,
                )
                Text(
                    text = "${(settings.volume * 100).toInt()}%",
                    style = hintStyle,
                    color = labelColor,
                )
            }
        }
    }
}
