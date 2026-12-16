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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.nativebridge.NativeAudioBridge
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch
import java.util.Locale

/** 动态范围扩展小板块（更多 > 音效，紧跟多段压缩之后展示、链路里在多段压缩之前处理）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ExpanderSection(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
) {
    val labelStyle = MaterialTheme.typography.labelMedium
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val hintStyle = MaterialTheme.typography.bodySmall
    val nativeReady = remember { NativeAudioBridge.isUsable }

    fun emit(
        enabled: Boolean = state.expanderEnabled,
        mode: Int = state.expanderMode,
        thresholdDb: Float = state.expanderThresholdDb,
        ratio: Float = state.expanderRatio,
        attackMs: Float = state.expanderAttackMs,
        releaseMs: Float = state.expanderReleaseMs,
    ) {
        onIntent(
            PlayerIntent.ExpanderChanged(
                enabled, mode, thresholdDb, ratio, attackMs, releaseMs,
            ),
        )
    }

    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("动态范围扩展（C 层处理）", style = labelStyle, color = labelColor)
            Spacer(Modifier.width(8.dp))
            CapsuleSwitch(
                checked = state.expanderEnabled,
                onCheckedChange = { emit(enabled = it) },
            )
        }
        run { // 滑块全露，关时置灰
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CapsuleChip(
                    selected = state.expanderMode == 0,
                    enabled = nativeReady && state.expanderEnabled,
                    onClick = { emit(mode = 0) },
                    label = { Text("向下扩展 · 压底噪") },
                )
                CapsuleChip(
                    selected = state.expanderMode == 1,
                    enabled = nativeReady && state.expanderEnabled,
                    onClick = { emit(mode = 1) },
                    label = { Text("向上扩展 · 恢复冲击") },
                )
            }
            Text(
                text = "阈值 " + String.format(
                    Locale.US, "%.0f dB", state.expanderThresholdDb,
                ) + listOf("（以上信号被抬高）", "（以下信号被压低）")
                    [(state.expanderMode == 0).compareTo(false)],
                style = hintStyle, color = labelColor,
                modifier = Modifier.padding(top = 6.dp),
            )
            CapsuleSlider(
                value = state.expanderThresholdDb,
                enabled = state.expanderEnabled,
                onValueChange = { emit(thresholdDb = it) },
                valueRange = -60f..0f,
            )
            Text(
                text = "扩展比率 " + String.format(
                    Locale.US, "%.1f:1", state.expanderRatio,
                ) + "（1:1 = 不扩展）",
                style = hintStyle, color = labelColor,
                modifier = Modifier.padding(top = 6.dp),
            )
            CapsuleSlider(
                value = state.expanderRatio,
                enabled = state.expanderEnabled,
                onValueChange = { emit(ratio = it) },
                valueRange = 1f..10f,
            )
            Text(
                text = "包络 attack " + String.format(
                    Locale.US, "%.0f ms", state.expanderAttackMs,
                ) + " · release " + String.format(
                    Locale.US, "%.0f ms", state.expanderReleaseMs,
                ),
                style = hintStyle, color = labelColor,
                modifier = Modifier.padding(top = 6.dp),
            )
            CapsuleSlider(
                value = state.expanderAttackMs,
                enabled = state.expanderEnabled,
                onValueChange = { emit(attackMs = it) },
                valueRange = 0.1f..100f,
            )
            CapsuleSlider(
                value = state.expanderReleaseMs,
                enabled = state.expanderEnabled,
                onValueChange = { emit(releaseMs = it) },
                valueRange = 10f..1000f,
            )
            Text(
                text = "上推子 attack（包络上升）、下推子 release（包络回落）。" +
                    "向下扩展时 release 太快会抽吸；向上扩展时 attack " +
                    "决定峰值抬起的速度。",
                style = hintStyle, color = labelColor,
            )
        }
        Text(
            text = listOf(
                "native 库不可用：动态范围扩展暂时不能用，不会拿假效果糊过去。",
                "链路顺序：EQ → 扩展器 → 多段压缩 → 混响。先扩展再压缩：" +
                    "向下扩展先压底噪，多段压缩的增益才不会把底噪抬起来；" +
                    "向上扩展的峰值由多段压缩限幅兜底。两者可以同时开，" +
                    "但方向相反（放大动态 vs 压小动态），同时拉满会互相" +
                    "抵消甚至泵动。向下最大衰减 30dB（不做硬门限），" +
                    "向上最大增益 +12dB 并软限幅防削波。关掉时逐字节直通。",
            )[nativeReady.compareTo(false)],
            style = hintStyle, color = labelColor,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}
