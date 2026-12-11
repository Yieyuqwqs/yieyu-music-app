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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.nativebridge.NativeCrossfeed
import com.yieyu.core.nativebridge.NativeHeadphoneEq
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch

/**
 * 耳机小板块（更多 > 音效）：耳机校正 EQ + Crossfeed 串音。
 *
 * 两者都是「耳机这一端」的修正，放在效果链最末（Crossfeed 收窄
 * 低频声像，校正 EQ 最后校频响），与 31 段 EQ（调音口味）是
 * 两回事，可以叠加。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HeadphoneSection(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
) {
    val labelStyle = MaterialTheme.typography.labelMedium
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val hintStyle = MaterialTheme.typography.bodySmall
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Text(
                text = "耳机校正（AutoEq）",
                style = labelStyle,
                color = labelColor,
            )
            Spacer(Modifier.width(8.dp))
            CapsuleSwitch(
                checked = state.headphoneEqEnabled,
                onCheckedChange = { enabled ->
                    onIntent(
                        PlayerIntent.HeadphoneEqChanged(
                            enabled = enabled,
                            profile = state.headphoneProfile,
                            strength = state.headphoneStrength,
                        ),
                    )
                },
            )
        }
        // 目录与 native 曲线表对不上（so 不可用/缺符号）时如实说，
        // 不列型号让人选了个假的
        val catalogReady = remember { NativeHeadphoneEq.catalogMatchesNative }
        if (!catalogReady) {
            Text(
                text = "校正曲线表没加载（so 不可用）：耳机校正暂时不能用，不会拿假曲线糊过去。",
                style = hintStyle,
                color = labelColor,
                modifier = Modifier.padding(top = 6.dp),
            )
        } else {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NativeHeadphoneEq.PROFILES.forEach { profile ->
                    CapsuleChip(
                        selected = state.headphoneEqEnabled &&
                            state.headphoneProfile == profile.id,
                        onClick = {
                            // 点型号即启用：选了型号却还要再开开关是多余一步
                            onIntent(
                                PlayerIntent.HeadphoneEqChanged(
                                    enabled = true,
                                    profile = profile.id,
                                    strength = state.headphoneStrength,
                                ),
                            )
                        },
                        label = { Text(profile.name) },
                    )
                }
            }
            if (state.headphoneEqEnabled) {
                val current = NativeHeadphoneEq.PROFILES
                    .firstOrNull { it.id == state.headphoneProfile }
                Text(
                    text = "强度 " + (state.headphoneStrength * 100).toInt() + "%" +
                        (current?.let { " · ${it.name}（测量：${it.source}）" } ?: ""),
                    style = hintStyle,
                    color = labelColor,
                    modifier = Modifier.padding(top = 6.dp),
                )
                CapsuleSlider(
                    value = state.headphoneStrength,
                    onValueChange = { strength ->
                        onIntent(
                            PlayerIntent.HeadphoneEqChanged(
                                enabled = true,
                                profile = state.headphoneProfile,
                                strength = strength,
                            ),
                        )
                    },
                    valueRange = 0f..1f,
                )
            }
            Text(
                text = "曲线来自 AutoEq 公开数据（MIT 许可），校正到 Harman 目标；" +
                    "含前置增益防削波，100% 是原样曲线，觉得过头就往下调强度。" +
                    "型号名里的耳罩/降噪模式与测量条件一致，佩戴差异会影响贴合度。",
                style = hintStyle,
                color = labelColor,
                modifier = Modifier.padding(top = 6.dp),
            )
        }

        Text(
            text = "Crossfeed 串音",
            style = labelStyle,
            color = labelColor,
            modifier = Modifier.padding(top = 16.dp),
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CROSSFEED_LEVELS.forEach { (label, strength) ->
                CapsuleChip(
                    selected = state.crossfeedStrength == strength,
                    onClick = { onIntent(PlayerIntent.CrossfeedChanged(strength)) },
                    label = { Text(label) },
                )
            }
        }
        Text(
            text = "模拟扬声器听音的耳间串扰：对侧低频延迟约 0.27ms 混入本侧，" +
                "极端左右分离的录音不再「在脑子里」。中置人声与单声道内容原样不动；" +
                "与头追空间音频是两种空间化，建议二选一。",
            style = hintStyle,
            color = labelColor,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

/** Crossfeed 四档：关/弱/中/强 → 内核强度（顺序即档位，只许往后追加） */
internal val CROSSFEED_LEVELS = listOf(
    "关" to 0f,
    "弱" to NativeCrossfeed.STRENGTH_WEAK,
    "中" to NativeCrossfeed.STRENGTH_MEDIUM,
    "强" to NativeCrossfeed.STRENGTH_STRONG,
)
