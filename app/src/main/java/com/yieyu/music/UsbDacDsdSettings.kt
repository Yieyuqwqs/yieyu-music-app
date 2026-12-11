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

/**
 * USB DAC 直通与 DSD 设置页（设置 → 播放与歌词 → USB DAC 与 DSD）：
 * 设备 / 直通 / DoP / DSD 播放四小节，状态全部读播放器实测值，
 * 能力边界文案来自 BitPerfectLogic，界面不另编一套口径。
 *
 * 如实边界（页内也写明）：
 * - 直通是系统混音直通，不是硬件独占（Android 公开 API 拿不到独占通道）；
 * - 没检测到 DAC 时开关只是意图，不生效、不旁路音效；
 * - DoP 只在直通生效且 DAC 报告载波率+24bit 时给开，认不出就是噪声；
 * - DSD 默认转 176.4kHz PCM 播放，多声道只取前两声道，DST 不支持。
 */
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
    if (bitPerfect.devicePresent) {
        SettingsInfoRow("已检测到", bitPerfect.deviceName ?: "USB 音频设备")
        SettingsInfoRow("报告能力", bitPerfect.capabilityLabel ?: "未报告")
    } else {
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
    SettingsNote(
        "输出格式是链尾探针实测的「送进系统混音器的格式」" +
            "（采样率/位深/声道），不是源文件标签；系统混音器之后是否再" +
            "重采样公开 API 读不到，只能按 DAC 报告能力推断并在下面明说。",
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
    if (bitPerfect.detail.isNotEmpty()) {
        SettingsNote(bitPerfect.detail)
    }
    if (bitPerfect.active) {
        SettingsInfoRow("音效链", "已全部旁路（频谱/波形分析同时冻结）")
        SettingsInfoRow("音量", "系统媒体音量 / DAC 硬件音量（本 App 不做软件衰减）")
    }
    SettingsNote(
        "边界说清：这是系统混音直通，不是硬件独占。Android 公开 API " +
            "拿不到 USB 独占通道（真独占需要 UAC 端点直驱，超出本批范围），" +
            "其他 App 和系统提示音仍可能混进来；源采样率不在 DAC 报告" +
            "能力内时系统会重采样，上面会如实显示目标与原因。",
    )

    SettingsSectionTitle("DoP（DSD over PCM）")
    SettingsToggleRow(
        title = "DSD 以 DoP 原样送 DAC",
        hint = bitPerfect.dopDetail,
        checked = bitPerfect.dopEnabled,
        // 不可用时不给开（认不出的 DoP 是满幅噪声）；已开着时允许关
        onChange = { enabled ->
            if (!enabled || bitPerfect.dopAvailable) {
                viewModel.setDopEnabled(enabled)
            }
        },
    )
    if (!bitPerfect.dopAvailable && !bitPerfect.dopEnabled) {
        SettingsNote("当前条件不满足，开关拨不动——原因见上面一行，不做假开关。")
    }

    SettingsSectionTitle("DSD 播放（DSF / DFF）")
    SettingsNote(
        "本地音乐扫描目录与「打开单个音频文件」都认 .dsf/.dff" +
            "（DSD64/128/256/512，标题/歌手/专辑/年份/封面尽力从 " +
            "ID3/DIIN 标签读）。默认流式转 176.4kHz PCM 播放" +
            "（恒定内存，可拖动定位）；多声道 DSD 只取前两声道；" +
            "DST 压缩的 DFF 不支持，会如实报错；损坏文件报错跳过不崩。" +
            "开启上面的 DoP 且条件满足时，DSD 不转 PCM、原样送 DAC。",
    )
    SettingsInfoRow(
        "当前曲",
        state.currentSong?.let { song ->
            if (bitPerfect.outputFormatLabel != null) {
                "${song.title} · 输出 ${bitPerfect.outputFormatLabel}"
            } else {
                song.title
            }
        } ?: "没有在播的歌",
    )
}
