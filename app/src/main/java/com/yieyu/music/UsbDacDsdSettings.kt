package com.yieyu.music

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.ui.LocalYieYuTokens
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import com.yieyu.core.ui.SettingsSectionTitle
import com.yieyu.core.ui.SettingsNote
import com.yieyu.core.ui.SettingsInfoRow
import com.yieyu.core.ui.SettingsToggleRow

/** USB DAC 直通与 DSD 设置页（设置 → 播放与歌词 → USB DAC 与 DSD）：
 * 设备 / 直通 / DoP / DSD 播放四小节，状态全部读播放器实测值。 */
@HiltViewModel
class UsbDacDsdViewModel @Inject constructor(
    private val player: MusicPlayer,
) : ViewModel() {

    val playbackState = player.state

    fun setUsbBitPerfect(enabled: Boolean) = player.setUsbBitPerfect(enabled)

    fun setDopEnabled(enabled: Boolean) = player.setDopEnabled(enabled)
}

@Composable
internal fun UsbDacDsdPage(
    viewModel: UsbDacDsdViewModel = hiltViewModel(),
) {
    val state by viewModel.playbackState.collectAsStateWithLifecycle()
    val bitPerfect = state.bitPerfect
    val tokens = LocalYieYuTokens.current

    SettingsSectionTitle("USB 音频设备")
    bitPerfect.devicePresent.takeIf { it }?.let { _ ->
        SettingsInfoRow("已检测到", bitPerfect.deviceName ?: "USB 音频设备")
        SettingsInfoRow("报告能力", bitPerfect.capabilityLabel ?: "未报告")
    } ?: run {
        SettingsInfoRow("已检测到", "未检测到 USB DAC")
        SettingsNote(
            "插上 USB DAC / USB 耳机后这里自动显示（不用重启 App）。" +
                "没检测到时下面的直通开关只是意图，不会生效、不会旁路音效，" +
                "更不会假装在直通。",
        )
    }
    SettingsInfoRow(
        "当前输出格式",
        bitPerfect.outputFormatLabel ?: "未起播（起播后实测显示）",
    )

    SettingsSectionTitle("USB DAC 直通（bit-perfect 意图）")
    SettingsToggleRow(
        title = "直通输出",
        hint = "开启且 DAC 在场时：旁路全部音效（EQ/混响/升频/平衡/空间/" +
            "倍速变调/主增益/响度/听力上限/淡化），路由钉到 DAC，" +
            "源采样率在 DAC 能力内时不重采样。注意听力上限同时失效，先调低音量。",
        checked = bitPerfect.enabled,
        onChange = viewModel::setUsbBitPerfect,
    )
    Text(
        text = bitPerfect.headline,
        style = MaterialTheme.typography.bodyMedium,
        color = tokens.onBackground,
    )
    bitPerfect.detail.isNotEmpty().takeIf { it }?.let { _ ->
    }
    bitPerfect.active.takeIf { it }?.let { _ ->
        SettingsInfoRow("音效链", "已全部旁路（频谱/波形分析同时冻结）")
        SettingsInfoRow("音量", "系统媒体音量 / DAC 硬件音量（本 App 不做软件衰减）")
    }

    SettingsSectionTitle("DoP（DSD over PCM）")
    SettingsToggleRow(
        title = "DSD 以 DoP 原样送 DAC",
        hint = bitPerfect.dopDetail,
        checked = bitPerfect.dopEnabled,
        // 不可用时不给开（认不出的 DoP 是满幅噪声）；已开着时允许关
        onChange = { enabled ->
            (!enabled || bitPerfect.dopAvailable).takeIf { it }?.let { _ ->
                viewModel.setDopEnabled(enabled)
            }
        },
    )
    (!bitPerfect.dopAvailable && !bitPerfect.dopEnabled).takeIf { it }?.let { _ ->
    }

    SettingsSectionTitle("DSD 播放（DSF / DFF）")
    SettingsInfoRow(
        "当前曲",
        state.currentSong?.let { song ->
            bitPerfect.outputFormatLabel?.let { label ->
                "${song.title} · 输出 $label"
            } ?: song.title
        } ?: "没有在播的歌",
    )
}
