package com.yieyu.music

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.DisposableEffect
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.yieyu.core.player.service.ChannelGuard
import com.yieyu.core.player.service.YieyuMediaNotificationProvider
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.yieyu.core.customsource.di.CustomSourceEntryPoint
import com.yieyu.core.customsource.ui.CustomSourceSettingsPage
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.BackupImportStrategy
import com.yieyu.core.domain.repository.BackupPreview
import com.yieyu.core.domain.repository.BackupRepository
import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.domain.repository.CarLyricMode
import com.yieyu.core.domain.repository.DownloadNameTemplate
import com.yieyu.core.domain.util.RomBackgroundGuide
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.player.PlayMode
import com.yieyu.core.ui.CapsuleRadio
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yieyu.core.ui.highlightClickable
import androidx.compose.foundation.clickable
import androidx.hilt.navigation.compose.hiltViewModel
import dagger.hilt.android.EntryPointAccessors
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.repository.FailureStep
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.ui.AppLanguage
import com.yieyu.core.ui.tr
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import com.yieyu.core.ui.SettingsNote
import com.yieyu.core.ui.SettingsToggleRow
import com.yieyu.core.ui.SettingsTechField
import com.yieyu.core.ui.formatSettingsBytes
import com.yieyu.core.ui.settingsErrorMessage
import com.yieyu.core.player.LocalSong
import com.yieyu.core.player.LocalMusicViewModel
import com.yieyu.core.ui.AppPrefs
import com.yieyu.core.ui.BottomBarStyle
import com.yieyu.core.domain.util.readBytesCapped


@Composable
internal fun PlaybackPage(state: SettingsUiState, viewModel: SettingsViewModel, externalPages: SettingsExternalPages) {
    val tokens = LocalYieYuTokens.current
    SettingRows(
        listOf(
            SettingRow.Note(id = "playback.note.instant", text = "改完立刻生效，不用点应用"),
            SettingRow.Title(id = "playback.quality.title", text = "音质与顺序"),
            SettingRow.Label(id = "playback.quality.label", text = "播放音质"),
            SettingRow.Note(
                id = "playback.quality.note",
                text = "与下载音质独立；切换后当前曲按新档位重新取链，服务端实际档位以播放页显示为准",
            ),
            SettingRow.Segmented(
                id = "playback.quality.segmented",
                options = AudioQuality.entries.map { it.label },
                selectedIndex = AudioQuality.entries.indexOf(state.playbackQuality),
                onSelect = { viewModel.onPlaybackQuality(AudioQuality.entries[it]) },
            ),
            SettingRow.Label(id = "playback.order.label", text = "播放顺序"),
            SettingRow.Segmented(
                id = "playback.order.segmented",
                options = listOf("列表循环", "单曲循环", "随机播放"),
                selectedIndex = state.playMode.ordinal,
                onSelect = { viewModel.onPlayMode(PlayMode.entries[it]) },
            ),
            SettingRow.Title(id = "playback.behavior.title", text = "播放行为"),
            SettingRow.Toggle(
                id = "playback.autoskip.toggle",
                title = "播放失败自动跳过",
                hint = "彻底取不到链的歌自动跳下一首（单曲循环 / 队列只有一首时不跳）",
                checked = state.autoSkipOnError,
                onChange = viewModel::onAutoSkipOnError,
            ),
            SettingRow.Toggle(
                id = "playback.autoplay.toggle",
                title = "启动后自动播放",
                hint = "冷启动接着播上次那首（默认只恢复队列，不自动出声）",
                checked = state.autoPlayOnStart,
                onChange = viewModel::onAutoPlayOnStart,
            ),
            SettingRow.Toggle(
                id = "playback.gapless.toggle",
                title = "无缝播放",
                hint = "提前解析下一首直链并预缓冲，切歌不停顿（倍速/变调/淡化在播放页调音面板）",
                checked = state.gaplessEnabled,
                onChange = viewModel::onGaplessEnabled,
            ),
            SettingRow.Title(id = "playback.focus.title", text = "声音打断"),
            SettingRow.Label(id = "playback.focus.label", text = "其他应用出声时"),
            SettingRow.Segmented(
                id = "playback.focus.segmented",
                options = listOf("暂停播放", "压低音量", "共同播放"),
                selectedIndex = when (state.audioFocusBehavior) {
                    AudioFocusBehavior.PAUSE -> 0
                    AudioFocusBehavior.DUCK -> 1
                    AudioFocusBehavior.NONE -> 2
                },
                onSelect = {
                    viewModel.onAudioFocusBehavior(
                        when (it) {
                            0 -> AudioFocusBehavior.PAUSE
                            1 -> AudioFocusBehavior.DUCK
                            else -> AudioFocusBehavior.NONE
                        },
                    )
                },
            ),
            // 压低百分比常显：非 DUCK 档灰掉不藏（切回压低档数值还在）
            SettingRow.Custom(id = "playback.duck.custom") {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "压低到的音量",
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.onBackground,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "${state.duckVolumePercent}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = tokens.onBackgroundVariant,
                    )
                }
                CapsuleSlider(
                    value = state.duckVolumePercent.toFloat(),
                    onValueChange = { viewModel.onDuckVolumePercent(it.roundToInt()) },
                    valueRange = 0f..100f,
                    steps = 99,
                    enabled = state.audioFocusBehavior == AudioFocusBehavior.DUCK,
                )
            },
            SettingRow.Toggle(
                id = "playback.pauseonnoisy.toggle",
                title = "耳机拔出时暂停",
                hint = "有线耳机拔出 / 蓝牙断开自动暂停，避免声音突然窜到外放；重新插上不自动出声",
                checked = state.pauseOnNoisy,
                onChange = viewModel::onPauseOnNoisy,
            ),
            SettingRow.Title(id = "playback.effects.title", text = "音效（EQ / 混响 / 环绕 / 空气感）"),
            SettingRow.Note(
                id = "playback.effects.note",
                text = "EQ、混响、环绕、Vinyl、Hi-Res 在播放页调音面板调；" +
                    "空气感在播放页「更多 → 音效」里调。参数已持久化，" +
                    "重启 App 自动恢复（HRTF 除外，见下）。这里只显示当前状态，不重复放一套开关。",
            ),
            SettingRow.Info(
                id = "playback.effects.info",
                label = "当前音效",
                value = state.effectSummary,
            ),
            SettingRow.Info(
                id = "playback.mastergain.info",
                label = "主增益",
                value = "${state.masterGainPercent}%",
            ),
            SettingRow.Note(
                id = "playback.hrtf.note",
                text = "HRTF 上次关 App 时开着，重启后没有自动恢复" +
                    "（传感器与耳机状态每次不同），需要的话在播放页调音面板手动打开",
                visible = state.hrtfPendingRestore,
            ),
            SettingRow.Toggle(
                id = "playback.loudness.toggle",
                title = "响度均衡（EBU R128）",
                hint = "按 Integrated LUFS 慢速拉平音量，真峰值天花板防爆，静音段冻结",
                checked = state.loudnessEnabled,
                onChange = viewModel::onLoudnessEnabled,
            ),
            // 档位恒显：开关关时置灰，不藏起来
            SettingRow.Label(id = "playback.loudness.label", text = "目标响度（LUFS）"),
            SettingRow.Segmented(
                id = "playback.loudness.segmented",
                enabled = state.loudnessEnabled,
                options = listOf("-20", "-18", "-16", "-14", "-12"),
                selectedIndex = listOf(-20f, -18f, -16f, -14f, -12f)
                    .indexOfFirst { kotlin.math.abs(it - state.loudnessTargetDb) < 0.5f }
                    .coerceAtLeast(0),
                onSelect = {
                    viewModel.onLoudnessTarget(listOf(-20f, -18f, -16f, -14f, -12f)[it])
                },
            ),
            SettingRow.Toggle(
                id = "playback.silence.toggle",
                title = "首尾静音裁剪",
                hint = "测到首部静音跳到内容起点（每曲只跳一次），尾部静音提前切歌；没测到不猜",
                checked = state.silenceTrimEnabled,
                onChange = viewModel::onSilenceTrimEnabled,
            ),
            SettingRow.Message(
                id = "playback.effects.message",
                state = state,
                anchor = SettingsMessageAnchor.EFFECTS,
            ),
            SettingRow.Title(id = "playback.datasaver.title", text = "省流量"),
            SettingRow.Toggle(
                id = "playback.datasaver.toggle",
                title = "省流量模式",
                hint = "计费网络（移动数据/计费热点）上自动把播放音质封顶到下面档位，" +
                    "回 WiFi 自动恢复你选的档位；不打断正在播的这首，下一首生效",
                checked = state.dataSaverEnabled,
                onChange = viewModel::onDataSaverEnabled,
            ),
            SettingRow.Label(id = "playback.datasaver.label", text = "计费网络音质上限"),
            SettingRow.Segmented(
                id = "playback.datasaver.segmented",
                enabled = state.dataSaverEnabled,
                options = AudioQuality.entries.map { it.label },
                selectedIndex = AudioQuality.entries.indexOf(state.dataSaverQuality),
                onSelect = { viewModel.onDataSaverQuality(AudioQuality.entries[it]) },
            ),
            SettingRow.Info(
                id = "playback.network.info",
                label = "当前网络",
                value = when {
                    state.dataSaverActive ->
                        "计费网络 · 省流量封顶中（上限 ${state.dataSaverQuality.label}）"
                    state.meteredNetwork -> "计费网络"
                    else -> "非计费网络（WiFi 等）"
                },
            ),
            SettingRow.Message(
                id = "playback.playback.message",
                state = state,
                anchor = SettingsMessageAnchor.PLAYBACK,
            ),
            SettingRow.Title(id = "playback.dlna.title", text = "DLNA 投屏"),
            SettingRow.Custom(id = "playback.dlna.custom") { externalPages.dlnaSection() },
            SettingRow.Title(id = "playback.alarm.title", text = "音乐闹钟"),
            SettingRow.Custom(id = "playback.alarm.custom") { externalPages.alarmSection() },
        ),
    )
}
