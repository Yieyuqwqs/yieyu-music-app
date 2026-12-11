package com.yieyu.feature.player

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch

/**
 * 修复小板块（更多 > 音效）：去削波 + 降噪。
 *
 * 两者都在效果链最前面（主增益后、人声/EQ 前）修源信号：削波谐波与
 * 底噪先处理，后面的分离/均衡/压缩才不会把它们一起放大。
 * 从未开启时零延迟零成本；开启过后本会话常驻约 46ms 延迟线
 * （44.1/48k），关掉逐字节直通，切换只有干湿平滑——文案如实标注，
 * 不假装无延迟。
 */
@Composable
internal fun RestoreSection(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
) {
    val labelStyle = MaterialTheme.typography.labelMedium
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val hintStyle = MaterialTheme.typography.bodySmall

    fun emit(
        declipEnabled: Boolean = state.declipEnabled,
        declipStrength: Float = state.declipStrength,
        denoiseEnabled: Boolean = state.denoiseEnabled,
        denoiseStrength: Float = state.denoiseStrength,
    ) {
        onIntent(
            PlayerIntent.RestoreChanged(
                declipEnabled = declipEnabled,
                declipStrength = declipStrength,
                denoiseEnabled = denoiseEnabled,
                denoiseStrength = denoiseStrength,
            ),
        )
    }

    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = "去削波", style = labelStyle, color = labelColor)
            Spacer(Modifier.width(8.dp))
            CapsuleSwitch(
                checked = state.declipEnabled,
                onCheckedChange = { emit(declipEnabled = it) },
            )
        }
        if (state.declipEnabled) {
            Text(
                text = "强度 " + (state.declipStrength * 100).toInt() + "%",
                style = hintStyle,
                color = labelColor,
                modifier = Modifier.padding(top = 6.dp),
            )
            CapsuleSlider(
                value = state.declipStrength,
                onValueChange = { emit(declipStrength = it) },
                valueRange = 0f..1f,
            )
        }
        Text(
            text = "检出被削成平台的峰顶并插值修复，适合爆音/过载的老录音与" +
                "响度战争母带。修复峰值高于平台，开启时整体约降 1.7dB 留余量；" +
                "软饱和压扁的波形没有平台，修不了也不会假装修。",
            style = hintStyle,
            color = labelColor,
            modifier = Modifier.padding(top = 6.dp),
        )

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = "降噪", style = labelStyle, color = labelColor)
            Spacer(Modifier.width(8.dp))
            CapsuleSwitch(
                checked = state.denoiseEnabled,
                onCheckedChange = { emit(denoiseEnabled = it) },
            )
        }
        if (state.denoiseEnabled) {
            Text(
                text = "强度 " + (state.denoiseStrength * 100).toInt() + "%",
                style = hintStyle,
                color = labelColor,
                modifier = Modifier.padding(top = 6.dp),
            )
            CapsuleSlider(
                value = state.denoiseStrength,
                onValueChange = { emit(denoiseStrength = it) },
                valueRange = 0f..1f,
            )
        }
        Text(
            text = "谱减降噪，对磁带嘶声、老录音底噪这类恒定底噪有效；不是 AI " +
                "降噪，强度拉满时混响尾巴等弱细节也会被压低。噪声估计约需 " +
                "1~2 秒收敛，刚开启或切歌时效果渐入。",
            style = hintStyle,
            color = labelColor,
            modifier = Modifier.padding(top = 6.dp),
        )
        if (state.declipEnabled || state.denoiseEnabled) {
            Text(
                text = "修复开启后音频延迟约 46ms（歌词/进度时钟不补偿，" +
                    "小于一行歌词的粒度）；两项都关后逐字节直通，" +
                    "切歌/重新播放后延迟消失。",
                style = hintStyle,
                color = labelColor,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}
