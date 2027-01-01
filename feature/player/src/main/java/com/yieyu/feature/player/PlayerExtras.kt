package com.yieyu.feature.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width

import androidx.compose.foundation.layout.Spacer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.foundation.clickable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.yieyu.core.domain.model.EqCurves
import com.yieyu.core.nativebridge.NativeAudioBridge
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Locale

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch
import com.yieyu.core.player.PlayMode
import com.yieyu.core.player.ReverbIr

/** 滑杆行规格：标签+值+范围+回调一表声明，visible 决定入不入列（原各小节条件滑杆的显隐时机与布局不变，
 * topPadding/steps 逐行带）。 */
private data class SliderRowSpec(
    val id: String,
    val visible: Boolean,
    val label: String,
    val value: Float,
    val range: ClosedFloatingPointRange<Float>,
    val steps: Int = 0,
    val topPadding: Dp = 6.dp,
    val onChange: (Float) -> Unit,
)

@Composable
private fun SliderRows(rows: List<SliderRowSpec>) {
    rows.filter { it.visible }.forEach { row ->
        key(row.id) {
            Text(
                text = row.label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = row.topPadding),
            )
            CapsuleSlider(
                value = row.value,
                onValueChange = row.onChange,
                valueRange = row.range,
                steps = row.steps,
            )
        }
    }
}

/** 音质提示行规格：切换中带转圈行 / 省流量纯文本行，形态由 spinning 入表 */
private data class QualityNoticeSpec(
    val id: String,
    val visible: Boolean,
    val text: String,
    val spinning: Boolean,
    val color: Color,
    val topPadding: Dp,
)

@Composable
private fun QualityNotices(notices: List<QualityNoticeSpec>) {
    notices.filter { it.visible }.forEach { notice ->
        key(notice.id) {
            listOf<@Composable () -> Unit>(
                {
                    Text(
                        text = notice.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = notice.color,
                        modifier = Modifier.padding(top = notice.topPadding),
                    )
                },
                {
                    Row(
                        modifier = Modifier.padding(top = notice.topPadding),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        BufferingSpinner(
                            color = MaterialTheme.colorScheme.primary,
                            size = 16.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = notice.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = notice.color,
                        )
                    }
                },
            )[notice.spinning.compareTo(false)]()
        }
    }
}

/** 音质小节：档位 + 实际音质/省流量说明。原整页 TuningDialog 已拆板块：音质由次控制行 HQ 直达，
 * 播放工具进「更多 > 播放」，其余音效进「更多 > 音效」。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QualitySection(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
) {
    Column {
        Text(
            text = "音质档位",

            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AudioQuality.entries.forEach { quality ->
                CapsuleChip(
                    selected = state.quality == quality,
                    onClick = { onIntent(PlayerIntent.QualityChanged(quality)) },
                    // 切换中禁用连点，避免解析竞态
                    enabled = !state.isQualitySwitching,
                    label = { Text(quality.label) },
                )
            }
        }
        // 提示行表：切换中转圈行 + 省流量封顶说明（档位高亮仍是用户档位，
        // 实际解析已被封顶，不说清用户会以为选了 FLAC 却在听 128k 是降档）
        QualityNotices(
            listOf(
                QualityNoticeSpec(
                    id = "quality.switching",
                    visible = state.isQualitySwitching,
                    text = "正在切换到${state.quality.label}…",
                    spinning = true,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    topPadding = 8.dp,
                ),
                QualityNoticeSpec(
                    id = "quality.dataSaver",
                    visible = state.dataSaverActive,
                    text = "省流量模式：计费网络上音质封顶 ${state.dataSaverQuality.label}" +
                        "（回 WiFi 自动恢复 ${state.quality.label}，当前这首不打断）",
                    spinning = false,
                    color = MaterialTheme.colorScheme.tertiary,
                    topPadding = 4.dp,
                ),
            ),
        )
        // 实际音质以解析服务回报为准，可能低于请求档，如实显示
        state.actualQuality?.let { actual ->
            Text(
                text = "当前实际音质：${actual.label}" +
                    actual.takeIf { it != state.quality }
                        ?.let { "（请求 ${state.quality.label}，服务端降档）" }
                        .orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/** 音效小节（更多 > 音效）：主增益 / 味精 / EQ 预设与自存曲线 /混响 / 升频 / HRTF /
 * 环绕。31 段编辑器入口在板块面板里单独一行。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AudioSection(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
    part: String = "reverb",
) {
    Column {
        when (part) {
            "gain" -> {
        Text(
            text = "主增益（C 层处理）：${(state.gain * 100).toInt()}%",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 16.dp),
        )
        CapsuleSlider(
            value = state.gain,
            onValueChange = { onIntent(PlayerIntent.GainChanged(it)) },
            valueRange = 0.5f..2.0f,
        )

            }
            "vinyl" -> {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Text(
                text = "味精 · 黑胶/胆机",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(8.dp))
            CapsuleSwitch(
                checked = state.vinylEnabled,
                onCheckedChange = { onIntent(PlayerIntent.VinylToggled(it)) },
            )
        }
        CapsuleSlider(
            value = state.vinylAmount,
            onValueChange = { onIntent(PlayerIntent.VinylAmountChanged(it)) },
            valueRange = 0f..1f,
        )
        Text(
            text = "含胆机偶次谐波、稀疏黑胶颗粒、内摇抖晃；关掉时逐字节直通。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

            }
            "eq" -> {
        Text(
            text = "31 段均衡（C 层处理）",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 16.dp),
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            EqPreset.entries.forEach { preset ->
                CapsuleChip(
                    // 选了自定义曲线时，内置芯片不高亮，避免两处同时选中
                    selected = state.eqCustomName == null && state.eqPreset == preset,
                    onClick = { onIntent(PlayerIntent.EqPresetChanged(preset)) },
                    label = { Text(preset.label) },
                )
            }
        }
        val curvesReady = remember { NativeAudioBridge.eqPresetCount > 0 }
        Text(
            text = listOf(
                "曲线表没加载（so 不可用）：均衡器暂时不能用，不会拿假曲线糊过去。",
                "10 组曲线与老项目预设逐段对齐（峰峰 8~15dB）；「关」时完全旁路。",
            )[curvesReady.compareTo(false)],
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp),
        )

        // 用户自存曲线：点一下应用；点名字后面的 × 删除（删除要二次确认）
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            state.customEqPresets.forEach { curve ->
                CapsuleChip(
                    selected = state.eqCustomName == curve.name,
                    onClick = { onIntent(PlayerIntent.EqCustomApplied(curve.name)) },
                ) {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text(curve.name)
                        Text(
                            text = "×",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier
                                .padding(start = 6.dp)
                                .clickable { onIntent(PlayerIntent.EqCustomRequestDelete(curve.name)) }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    }
                }
            }
            CapsuleChip(
                selected = false,
                onClick = { onIntent(PlayerIntent.ToggleEqSaveDialog) },
                label = { Text("存当前曲线") },
            )
        }

            }
            "vocal" -> {
        Text(
            text = "人声（C 层处理）",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 16.dp),
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("原唱", "伴奏", "人声增强").forEachIndexed { mode, label ->
                CapsuleChip(
                    selected = state.vocalMode == mode,
                    onClick = {
                        onIntent(PlayerIntent.VocalChanged(mode, state.vocalStrength))
                    },
                    label = { Text(label) },
                )
            }
        }
        SliderRows(
            listOf(
                SliderRowSpec(
                    id = "vocal.strength",
                    visible = state.vocalMode != 0,
                    label = "强度 " + (state.vocalStrength * 100).toInt() + "%",
                    value = state.vocalStrength,
                    range = 0f..1f,
                    onChange = {
                        onIntent(PlayerIntent.VocalChanged(state.vocalMode, it))
                    },
                ),
            ),
        )
        Text(
            text = "中置声道软掩蔽分离，不是 AI 分轨：混响/合唱里的人声会残留，" +
                "居中的乐器会一起被压/抬，单声道歌曲无法分离（原样播放）。" +
                "首次启用有约 46ms 延迟跳变，启用后声音比歌词晚约 46ms（不补偿进度）；" +
                "切歌/seek 后回原唱恢复零延迟。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp),
        )

            }
            "reverb" -> {
        Text(
            text = "混响（C 层处理）" +
                state.reverbPreset.takeIf { it != 0 }?.let {
                    listOf(" · 算法内核（没取到 IR）", " · 真实 IR")[state.reverbIrReady.compareTo(false)]
                }.orEmpty(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 16.dp),
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            REVERB_PRESETS.forEachIndexed { index, label ->
                CapsuleChip(
                    // 合成/导入 IR 激活时内置房间芯片不高亮（不冒充）
                    selected = state.irSourceKind == 0 &&
                        state.reverbPreset == index,
                    onClick = {
                        onIntent(PlayerIntent.ReverbChanged(index, state.reverbWet))
                    },
                    label = { Text(label) },
                )
            }
        }
        SliderRows(
            listOf(
                SliderRowSpec(
                    id = "reverb.wet",
                    visible = state.reverbPreset != 0,
                    label = "效果音量 " + (state.reverbWet * 240).toInt() + "%",
                    value = state.reverbWet,
                    range = 0f..1f,
                    onChange = {
                        // 自定义 IR 时只调效果量，不触发内置房间重装
                        onIntent(
                            listOf(
                                PlayerIntent.ReverbChanged(state.reverbPreset, it),
                                PlayerIntent.ReverbWetChanged(it),
                            )[(state.irSourceKind != 0).compareTo(false)],
                        )
                    },
                ),
                SliderRowSpec(
                    id = "reverb.dry",
                    visible = state.reverbPreset != 0,
                    label = "原声音量 " + (state.reverbDry * 100).toInt() + "%",
                    value = state.reverbDry.coerceIn(0f, 2f),
                    range = 0f..2f,
                    onChange = { onIntent(PlayerIntent.ReverbDryChanged(it)) },
                ),
            ),
        )
        (state.irSourceKind != 0).takeIf { it }?.let { _ ->
            Text(
                text = "当前 IR：" + (state.irLabel ?: "自定义") +
                    listOf("（用户导入）", "（合成场馆，模型生成非实测采样）")
                        [(state.irSourceKind == 1).compareTo(false)] +
                    "。在「设置 → 房间与空间音效 → 音乐厅 IR 库」切换/管理；" +
                    "点上方任一内置房间即切回内置 IR。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        Text(
            text = "两个推子 = 老项目的原声/效果音量。每个房间**自带**一组校准值" +
                "（换房间时推子会自己跳过去，这是老项目的行为：同一张 IR 干湿配错就等于白装）。" +
                "取到 IR 走真实卷积，取不到用大厅参数兜底，上面会如实标出跑的是哪一种。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp),
        )

            }
            "hires" -> {
        Text(
            text = "升频输出（Hi-Res）",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 16.dp),
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HIRES_TARGETS.forEach { (rate, label) ->
                CapsuleChip(
                    selected = state.hiresTarget == rate,
                    onClick = { onIntent(PlayerIntent.HiresChanged(rate)) },
                    label = { Text(label) },
                )
            }
        }
        Text(
            text = "多相 Blackman sinc 重采样（48 抽头/相位）。换档会重建音频管道，" +
                "下一瞬间会有极短静音。中低端机 192k 可能吃力，卡就退回 96k。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

            }
            "hrtf" -> {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Text(
                text = "头追空间音频（HRTF）",

                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(8.dp))
            CapsuleSwitch(
                checked = state.hrtfEnabled,
                onCheckedChange = { onIntent(PlayerIntent.HrtfToggled(it)) },
            )
        }
        Text(
            text = when {
                state.hrtfPendingRestore && !state.hrtfEnabled ->
                    "上次关 App 时开着，重启后没有自动恢复（传感器与耳机状态每次不同），" +
                        "需要的话手动打开。"
                state.hrtfAvailable == true ->
                    "已可用：双耳渲染，转头时声场留在原地（需戴耳机才听得出来）。"
                state.hrtfAvailable == false ->
                    "不可用：这轮构建没链上 Steam Audio，开关不会假装生效。"
                else -> "打开开关后探测是否可用（需戴耳机才听得出来）。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

            }
            "surround" -> {
        Text(
            text = "环绕声（C 层处理）",


            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 16.dp),
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SURROUND_MODES.forEachIndexed { index, label ->
                CapsuleChip(
                    selected = state.surroundMode == index,
                    onClick = {
                        onIntent(
                            PlayerIntent.SurroundChanged(
                                mode = index,
                                amount = state.surroundAmount,
                                speedHz = state.surroundSpeed,
                            ),
                        )
                    },
                    label = { Text(label) },
                )
            }
        }
        SliderRows(
            listOf(
                SliderRowSpec(
                    id = "surround.amount",
                    visible = state.surroundMode != 0,
                    label = "强度 " + (state.surroundAmount * 100).toInt() + "%",
                    value = state.surroundAmount,
                    range = 0f..1f,
                    onChange = {
                        onIntent(
                            PlayerIntent.SurroundChanged(
                                mode = state.surroundMode,
                                amount = it,
                                speedHz = state.surroundSpeed,
                            ),
                        )
                    },
                ),
                SliderRowSpec(
                    id = "surround.speed",
                    visible = state.surroundMode == 3,
                    label = "速度 " +
                        String.format(Locale.US, "%.2f", state.surroundSpeed) + " Hz",
                    value = state.surroundSpeed,
                    range = 0.02f..0.6f,
                    topPadding = 0.dp,
                    onChange = {
                        onIntent(
                            PlayerIntent.SurroundChanged(
                                mode = state.surroundMode,
                                amount = state.surroundAmount,
                                speedHz = it,
                            ),
                        )
                    },
                ),
            ),
        )
        Text(
            text = "声场只加宽侧声道（人声不塌、低频不动）；沉浸加 4.2/6.1ms 交叉延迟；" +
                "旋转让声像按速度左右游走。单声道素材自动旁路。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp),
        )

            }
            "orbit" -> {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Text(
                text = "8D 旋转（绕头一圈）",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(8.dp))
            CapsuleSwitch(
                checked = state.orbit8dEnabled,
                onCheckedChange = {
                    onIntent(
                        PlayerIntent.Orbit8dChanged(
                            enabled = it,
                            speedHz = state.orbit8dSpeedHz,
                            strength = state.orbit8dStrength,
                        ),
                    )
                },
            )
        }
        SliderRows(
            listOf(
                SliderRowSpec(
                    id = "orbit.speed",
                    visible = state.orbit8dEnabled,
                    label = "速度 " + String.format(Locale.US, "%.2f", state.orbit8dSpeedHz) +
                        " Hz（一圈约 " +
                        String.format(Locale.US, "%.0f", 1f / state.orbit8dSpeedHz) + " 秒）",
                    value = state.orbit8dSpeedHz,
                    range = 0.02f..0.5f,
                    onChange = {
                        onIntent(
                            PlayerIntent.Orbit8dChanged(
                                enabled = true,
                                speedHz = it,
                                strength = state.orbit8dStrength,
                            ),
                        )
                    },
                ),
                SliderRowSpec(
                    id = "orbit.strength",
                    visible = state.orbit8dEnabled,
                    label = "强度 " + (state.orbit8dStrength * 100).toInt() + "%",
                    value = state.orbit8dStrength,
                    range = 0f..1f,
                    topPadding = 0.dp,
                    onChange = {
                        onIntent(
                            PlayerIntent.Orbit8dChanged(
                                enabled = true,
                                speedHz = state.orbit8dSpeedHz,
                                strength = it,
                            ),
                        )
                    },
                ),
            ),
        )
        Text(
            text = "把声源收成一点绕头旋转：耳间电平差 + 时差 + 头影低通三条双耳线索，" +
                "转到身后高频会被头挡住。戴耳机才听得出来；与环绕「旋转」叠加会打架，" +
                "二选一更干净。关掉逐字节直通。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp),
        )
            }
            else -> Unit
        }
    }

    // 两个子对话框挂在面板外面：各自是独立窗口，不影响面板滚动与布局
    if (state.eqSaveDialogOpen) {
        EqSaveDialog(
            initialName = suggestCurveName(state),
            onConfirm = { name ->
                // reducer 已关对话框，不能再 Toggle 一次把它翻回来
                onIntent(PlayerIntent.EqCustomSaveRequested(name))
            },
            onDismiss = { onIntent(PlayerIntent.ToggleEqSaveDialog) },
        )
    }
    state.eqDeleteCandidate?.let { name ->
        AlertDialog(
            onDismissRequest = { onIntent(PlayerIntent.EqCustomRequestDelete(null)) },
            title = { Text("删除「" + name + "」") },
            text = { Text("只删这条存下来的曲线，当前的 31 段设置不会跟着变。") },
            confirmButton = {
                TextButton(onClick = { onIntent(PlayerIntent.EqCustomDeleted(name)) }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { onIntent(PlayerIntent.EqCustomRequestDelete(null)) }) { Text("算了") }
            },
        )
    }
}

/** 播放工具（更多 > 播放）：倍速/变调/淡入淡出/无缝/定时/A-B。响度在音效板块。设置都进统一偏好（重启恢复），
 * 定时与 A-B 是运行时状态不持久化。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlaybackToolsSection(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
    part: String = "speed",
) {
    val labelStyle = MaterialTheme.typography.labelMedium
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val hintStyle = MaterialTheme.typography.bodySmall

    when (part) {
        "speed" -> {
    Text(
        text = "倍速（保调）：" + String.format(Locale.US, "%.2fx", state.speed),
        style = labelStyle, color = labelColor,
        modifier = Modifier.padding(top = 16.dp),
    )
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { speed ->
            CapsuleChip(
                selected = kotlin.math.abs(state.speed - speed) < 0.01f,
                onClick = { onIntent(PlayerIntent.SpeedChanged(speed)) },
                label = { Text(String.format(Locale.US, "%.2fx", speed)) },
            )
        }
    }
    CapsuleSlider(
        value = state.speed,
        onValueChange = { onIntent(PlayerIntent.SpeedChanged(it)) },
        valueRange = 0.5f..2f,
    )

        }
        "pitch" -> {
    Text(
        text = "变调（升降 key）：" + when {
            state.pitchSemitones > 0 -> "+" + state.pitchSemitones + " 半音"
            state.pitchSemitones < 0 -> state.pitchSemitones.toString() + " 半音"
            else -> "原调"
        },
        style = labelStyle, color = labelColor,
        modifier = Modifier.padding(top = 8.dp),
    )
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        (-6..6).forEach { semi ->
            CapsuleChip(
                selected = state.pitchSemitones == semi,
                onClick = { onIntent(PlayerIntent.PitchChanged(semi)) },
                label = {
                    Text(listOf("", "+")[(semi > 0).compareTo(false)] + semi)
                },
            )
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Text("高质量变速/变调", style = labelStyle, color = labelColor)
        Spacer(Modifier.width(8.dp))
        CapsuleSwitch(
            checked = state.hqStretch,
            onCheckedChange = { onIntent(PlayerIntent.HqStretchToggled(it)) },
        )
    }
    Text(
        text = listOf(
            "Media3 Sonic 时间拉伸：延迟低，幅度越大颤音与音质损失越明显。" +
                "开高质量换相位声码器，音色更好但多约 93ms 延迟。",
            "相位声码器（C 层）：音色与谐波保持明显更好，代价是声音比进度/" +
                "歌词晚约 93ms（44.1k），鼓点瞬态略涂抹。进度语义不变；" +
                "native 不可用或个别格式时自动回退 Sonic，倍速/变调照常生效。",
        )[state.hqStretch.compareTo(false)],
        style = hintStyle, color = labelColor,
        modifier = Modifier.padding(top = 4.dp),
    )

        }
        "crossfade" -> {
    Text(
        text = "切歌淡入淡出：" + state.crossfadeMs.takeIf { it > 0 }
            ?.let { String.format(Locale.US, "%.1f 秒", it / 1000f) }
            ?: "关",
        style = labelStyle, color = labelColor,
        modifier = Modifier.padding(top = 16.dp),
    )
    CapsuleSlider(
        value = state.crossfadeMs.toFloat(),
        onValueChange = { onIntent(PlayerIntent.CrossfadeChanged(it.toInt())) },
        valueRange = 0f..12_000f,
        steps = 23,
    )
    Text(
        text = "单播放器音量包络：曲尾淡出 + 下一首淡入（不是两首歌重叠混音）。" +
            "手动切歌淡入封顶 1.2 秒，不拖手感。",
        style = hintStyle, color = labelColor,
    )

        }
        "gapless" -> {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Text("无缝播放", style = labelStyle, color = labelColor)
        Spacer(Modifier.width(8.dp))
        CapsuleSwitch(
            checked = state.gaplessEnabled,
            onCheckedChange = { onIntent(PlayerIntent.GaplessToggled(it)) },
        )
    }
    Text(
        text = "提前解析下一首直链并预缓冲，切歌不停顿。解析服务慢时预取窗口内没拿到链，" +
            "切歌仍可能顿一下——延迟消不掉，只能提前。",
        style = hintStyle, color = labelColor,
    )

    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Text("首尾静音裁剪", style = labelStyle, color = labelColor)
        Spacer(Modifier.width(8.dp))
        CapsuleSwitch(
            checked = state.silenceTrimEnabled,
            onCheckedChange = { onIntent(PlayerIntent.SilenceTrimToggled(it)) },
        )
    }
    Text(
        text = "测到首部静音自动跳到内容起点（每曲只跳一次），尾部静音提前切歌；" +
            "没测到的部分不猜。A-B 循环优先，其次播完本曲停。",
        style = hintStyle, color = labelColor,
    )

        }
        "sleep" -> {
    Text(
        text = "定时关闭" + when {
            state.sleepAfterCurrent -> "：播完这首停"
            state.sleepRemainingMs != null ->
                "：剩 " + ((state.sleepRemainingMs + 59_999) / 60_000) + " 分钟"
            else -> ""
        },
        style = labelStyle, color = labelColor,
        modifier = Modifier.padding(top = 16.dp),
    )
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        listOf(10, 20, 30, 45, 60, 90).forEach { minutes ->
            CapsuleChip(
                selected = state.sleepRemainingMs != null &&
                    !state.sleepAfterCurrent &&
                    kotlin.math.abs(state.sleepRemainingMs - minutes * 60_000L) < 60_000L,
                onClick = { onIntent(PlayerIntent.SleepTimerSet(minutes, false)) },
                label = { Text(minutes.toString() + " 分钟") },
            )
        }
        CapsuleChip(
            selected = state.sleepAfterCurrent,
            onClick = { onIntent(PlayerIntent.SleepTimerSet(null, true)) },
            label = { Text("播完本曲") },
        )
        (state.sleepRemainingMs != null || state.sleepAfterCurrent)
            .takeIf { it }?.let { _ ->
            CapsuleChip(
                selected = false,
                onClick = { onIntent(PlayerIntent.SleepTimerCancelled) },
                label = { Text("取消定时") },
            )
        }
    }

        }
        "ab" -> {
    Text(
        text = "A-B 循环" + when {
            state.abLoopA != null && state.abLoopB != null ->
                "：" + com.yieyu.core.ui.formatDuration(state.abLoopA) +
                    " - " + com.yieyu.core.ui.formatDuration(state.abLoopB)
            state.abLoopA != null ->
                "：A=" + com.yieyu.core.ui.formatDuration(state.abLoopA) + "，待设 B"
            else -> ""
        },
        style = labelStyle, color = labelColor,
        modifier = Modifier.padding(top = 16.dp),
    )
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CapsuleChip(
            selected = state.abLoopA != null,
            onClick = { onIntent(PlayerIntent.AbLoopSetA) },
            label = { Text("设 A 点") },
        )
        CapsuleChip(
            selected = state.abLoopB != null,
            onClick = { onIntent(PlayerIntent.AbLoopSetB) },
            enabled = state.abLoopA != null,
            label = { Text("设 B 点") },
        )
        state.abLoopA?.let {
            CapsuleChip(
                selected = false,
                onClick = { onIntent(PlayerIntent.AbLoopCleared) },
                label = { Text("清除 A-B") },
            )
        }
    }
    Text(
        text = "在当前进度设点，B 必须晚于 A 至少 1 秒；切歌自动清除。",
        style = hintStyle, color = labelColor,
        modifier = Modifier.padding(top = 4.dp),
    )
        }
        else -> Unit
    }
}

/** 响度均衡小节（更多 > 音效）：从播放工具里拆出，按板块归类 */
@Composable
internal fun LoudnessSection(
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
            Text("响度均衡", style = labelStyle, color = labelColor)
            Spacer(Modifier.width(8.dp))
            CapsuleSwitch(
                checked = state.loudnessEnabled,
                onCheckedChange = {
                    onIntent(PlayerIntent.LoudnessChanged(it, state.loudnessTargetDb))
                },
            )
        }
        SliderRows(
            listOf(
                SliderRowSpec(
                    id = "loudness.target",
                    visible = state.loudnessEnabled,
                    label = "目标响度 " + state.loudnessTargetDb.toInt() + " LUFS" +
                        (state.loudnessMeasuredLufs?.let {
                            " · 实测 " + String.format(Locale.US, "%.1f LUFS", it)
                        } ?: " · 测量中…") +
                        (state.truePeakDbtp?.let {
                            " · 真峰值 " + String.format(Locale.US, "%.1f dBTP", it)
                        } ?: "") +
                        (state.loudnessGainDb?.let {
                            " · 当前补偿 " + String.format(Locale.US, "%+.1f dB", it)
                        } ?: ""),
                    value = state.loudnessTargetDb,
                    range = -20f..-12f,
                    steps = 7,
                    onChange = { onIntent(PlayerIntent.LoudnessChanged(true, it)) },
                ),
            ),
        )
        Text(
            text = "EBU R128 测量（Integrated LUFS + 真峰值天花板），慢速拉平（最多 ±12dB），" +
                "静音段冻结不泵动，歌内动态不动，不是压缩器。",
            style = hintStyle, color = labelColor,
        )
    }
}

/** 保存对话框默认名：按当前预设给个能改的名字，省得每次都手打 */
private fun suggestCurveName(state: PlayerUiState): String {
    val preset = state.eqCustomName ?: state.eqPreset.label
    return preset.takeIf { it == "关" || it == "平坦" }
        ?.let { "我的曲线" } ?: (preset + "改")
}

/** "存当前曲线"对话框。只做一件事：给当前 31 段起个名字。去空白、限长由域层 [EqCurves] 负责，
 * 这里只拦空输入（按钮置灰），不做第二套校验。 */
@Composable
private fun EqSaveDialog(
    initialName: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initialName.take(EqCurves.NAME_MAX)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("存成我的曲线") },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        it.takeIf { text -> text.length <= EqCurves.NAME_MAX }
                            ?.let { text -> name = text }
                    },
                    label = { Text("名称") },
                    singleLine = true,
                )
                Text(
                    text = "保存当前 31 段的全部增益（±12dB 内）。同名会覆盖前一条。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name) }, enabled = name.isNotBlank()) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/** 环绕模式标签。顺序必须与 C 层一致：0=关 1=声场 2=沉浸 3=旋转 —— 下标就是传给 native 的 mode，
 * 所以只允许往后追加，不能插队或重排。 */
internal val SURROUND_MODES = listOf("关", "声场", "沉浸", "旋转")

/** 升频目标率 → 标签。0 = 关；96k/192k 是输出采样率。手机实际能不能以 192k 输出由
 * AudioTrack 决定，选不了会退回系统默认（不出错）。 */
internal val HIRES_TARGETS = listOf(0 to "关", 96_000 to "96k", 192_000 to "192k")


/** 混响预设标签：直接取 ReverbIr.ROOMS，不再手写第二份。以前这里是手抄的一列字符串，
 * 和 C 层 preset 编号、和 assets 里的文件名三处对不上时没有任何机制拦住——加房间必然漏一处。 */
internal val REVERB_PRESETS = listOf("关") + ReverbIr.ROOMS.map { it.label }


/** 播放模式图标 */

fun PlayMode.icon(): ImageVector = when (this) {
    PlayMode.LIST_LOOP -> Icons.Filled.Repeat
    PlayMode.SINGLE_LOOP -> Icons.Filled.RepeatOne
    PlayMode.SHUFFLE -> Icons.Filled.Shuffle
}

