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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.nativebridge.NativeAudioBridge
import com.yieyu.core.nativebridge.NativeMultiband
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch
import java.util.Locale

/**
 * 多段压缩小板块（更多 > 音效）：四段压缩 + 激励器。
 *
 * 大板块→小板块的层级：开关与预设在第一层，手动段增益/阈值收在
 * 「手动调节」展开层里，不把八根推子平铺进音效页。预设数值从内核
 * 预设表读回（唯一数据源），手改任一推子自动变「自定义」。
 * so 不可用时如实标注，预设芯片禁用，不拿假数值糊过去。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MultibandSection(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
) {
    val labelStyle = MaterialTheme.typography.labelMedium
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val hintStyle = MaterialTheme.typography.bodySmall
    val nativeReady = remember { NativeAudioBridge.isUsable }
    var manualOpen by remember { mutableStateOf(false) }

    fun emit(
        enabled: Boolean = state.multibandEnabled,
        preset: Int = state.multibandPreset,
        gainDb: List<Float> = state.multibandGainDb,
        thresholdDb: List<Float> = state.multibandThresholdDb,
        ratio: List<Float> = state.multibandRatio,
        exciter: Float = state.multibandExciter,
    ) {
        onIntent(
            PlayerIntent.MultibandChanged(
                enabled, preset, gainDb, thresholdDb, ratio, exciter,
            ),
        )
    }

    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("多段压缩（C 层处理）", style = labelStyle, color = labelColor)
            Spacer(Modifier.width(8.dp))
            CapsuleSwitch(
                checked = state.multibandEnabled,
                onCheckedChange = { emit(enabled = it) },
            )
        }
        if (state.multibandEnabled) {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MULTIBAND_PRESETS.forEachIndexed { preset, label ->
                    CapsuleChip(
                        selected = state.multibandPreset == preset,
                        enabled = nativeReady,
                        onClick = {
                            // 预设数值以内核表为准，读不到就不下发（不编造）
                            NativeMultiband.presetParams(preset)?.let { params ->
                                emit(
                                    preset = preset,
                                    gainDb = params.gainDb,
                                    thresholdDb = params.thresholdDb,
                                    ratio = params.ratio,
                                    exciter = params.exciter,
                                )
                            }
                        },
                        label = { Text(label) },
                    )
                }
                CapsuleChip(
                    selected = state.multibandPreset == MULTIBAND_CUSTOM,
                    onClick = { manualOpen = !manualOpen },
                    label = { Text(if (manualOpen) "收起手动" else "手动调节") },
                )
            }
            Text(
                text = "激励器谐波 " + (state.multibandExciter * 100).toInt() + "%",
                style = hintStyle, color = labelColor,
                modifier = Modifier.padding(top = 6.dp),
            )
            CapsuleSlider(
                value = state.multibandExciter,
                onValueChange = {
                    emit(preset = MULTIBAND_CUSTOM, exciter = it)
                },
                valueRange = 0f..1f,
            )
            if (manualOpen) {
                MULTIBAND_BAND_LABELS.forEachIndexed { band, label ->
                    Text(
                        text = label + " 增益 " + String.format(
                            Locale.US, "%+.1f dB", state.multibandGainDb[band],
                        ) + " · 阈值 " + String.format(
                            Locale.US, "%.0f dB", state.multibandThresholdDb[band],
                        ) + " · 压缩比 " + String.format(
                            Locale.US, "%.1f:1", state.multibandRatio[band],
                        ),
                        style = hintStyle, color = labelColor,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    CapsuleSlider(
                        value = state.multibandGainDb[band],
                        onValueChange = { value ->
                            emit(
                                preset = MULTIBAND_CUSTOM,
                                gainDb = state.multibandGainDb.toMutableList()
                                    .also { it[band] = value },
                            )
                        },
                        valueRange = -12f..12f,
                    )
                    CapsuleSlider(
                        value = state.multibandThresholdDb[band],
                        onValueChange = { value ->
                            emit(
                                preset = MULTIBAND_CUSTOM,
                                thresholdDb = state.multibandThresholdDb
                                    .toMutableList().also { it[band] = value },
                            )
                        },
                        valueRange = -48f..0f,
                    )
                }
                Text(
                    text = "每段两根推子：上增益（-12..+12dB）、下阈值（-48..0dB）；" +
                        "压缩比由预设给出。手改后预设变「自定义」，数值照常保存。",
                    style = hintStyle, color = labelColor,
                )
            }
        }
        Text(
            text = if (nativeReady) {
                "Linkwitz-Riley 四分频（200Hz/1kHz/4kHz）分别压缩，激励器生成" +
                    "谐波补空气感，末端软限幅防削波。关掉时逐字节直通。"
            } else {
                "native 库不可用：多段压缩暂时不能用，不会拿假效果糊过去。"
            },
            style = hintStyle, color = labelColor,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

/** 预设标签与内核编号对齐：0 平坦 1 低音增强 2 人声清晰 3 高频空气感 */
private val MULTIBAND_PRESETS = listOf("平坦", "低音增强", "人声清晰", "高频空气感")
private const val MULTIBAND_CUSTOM = 4
private val MULTIBAND_BAND_LABELS = listOf(
    "低频 <200Hz", "中低 200-1kHz", "中高 1k-4kHz", "高频 >4kHz",
)
