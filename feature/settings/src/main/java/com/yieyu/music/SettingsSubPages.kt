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

/** 设置子页内容：每个子页只放该主题的项，项多时子页内再按小节分组（如播放设置 → 音质与顺序 / 播放行为 /
 * 声音打断 / 音效 / 省流量），不把所有开关堆成一个长页。 */
@Composable
fun SettingsPageContent(
    page: SettingsPage,
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onNavigate: (SettingsPage) -> Unit,
    onClearCacheRequest: () -> Unit,
    onDeleteDownloadsRequest: () -> Unit,
    externalPages: SettingsExternalPages = SettingsExternalPages(),
) {
    when (page) {
        SettingsPage.GENERAL -> GeneralPage(state, onNavigate)
        SettingsPage.THEME -> ThemePage()
        SettingsPage.INTERFACE -> InterfacePage(onNavigate, externalPages)
        SettingsPage.PLAYBACK -> PlaybackPage(state, viewModel, externalPages)
        SettingsPage.LISTEN_TOGETHER -> externalPages.together()
        SettingsPage.USB_DAC_DSD -> UsbDacDsdPage()
        SettingsPage.PLAYER -> PlayerPage()
        SettingsPage.LYRIC_APP -> LyricAppPage(onNavigate)
        SettingsPage.DESKTOP_LYRIC -> DesktopLyricSettingsSection()
        SettingsPage.NOTIFICATION -> NotificationPage(state, viewModel, onNavigate)
        SettingsPage.STEM -> externalPages.stem()
        SettingsPage.PRACTICE -> externalPages.practice()
        SettingsPage.HEARING -> externalPages.hearing()
        SettingsPage.SPATIAL -> externalPages.spatial()
        SettingsPage.ROOM_IR -> externalPages.roomIr()
        SettingsPage.GESTURE_SKIP -> externalPages.gestureSkip()
        SettingsPage.FOCUS_STATS -> externalPages.focusStats()
        SettingsPage.ACCOUNTS -> AccountsPage(state)
        SettingsPage.RESOLVER -> ResolverPage(state, viewModel)
        SettingsPage.LOCAL_MUSIC -> LocalMusicPage(onNavigate)
        SettingsPage.DOWNLOAD -> DownloadPage(state, viewModel)
        SettingsPage.CACHE -> CachePage(state, viewModel, onClearCacheRequest, onDeleteDownloadsRequest)
        SettingsPage.BACKUP -> BackupSettingsPage(viewModel)
        SettingsPage.ADVANCED -> AdvancedPage(state, onNavigate)
        SettingsPage.ABOUT -> AboutPage(state, onNavigate)
        SettingsPage.FORMAL_REPORT -> FormalReportPage()
    }
}

/** 启动系统文件/目录选择器：设备上没有可用选择器时走 [onMissingPicker] 如实报错（各页文案不同），
 * 不让 ActivityNotFoundException 崩页面。 */
private inline fun launchFilePicker(
    onMissingPicker: () -> Unit,
    launch: () -> Unit,
) {
    try {
        launch()
    } catch (e: ActivityNotFoundException) {
        onMissingPicker()
    }
}

// ---------------------------------------------------------------- 通用与个性化

@Composable
private fun GeneralPage(state: SettingsUiState, onNavigate: (SettingsPage) -> Unit) {
    val context = LocalContext.current
    // 震动开关：app_prefs / haptics_enabled（默认 true），根布局按此门控 LocalHapticFeedback
    val prefs = remember(context) {
        context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
    }
    // 不用 rememberSaveable：保存的旧值会在备份恢复改了偏好后回放，
    // 开关显示与真实门控不一致。每次进页现读偏好才是真相
    var hapticsEnabled by remember(prefs) {
        mutableStateOf(prefs.getBoolean("haptics_enabled", true))
    }

    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    SettingRows(
        listOf(
            SettingRow.Title(id = "general.language.title", text = tr("语言", "Language")),
            SettingRow.Segmented(
                id = "general.language.segmented",
                options = AppLanguage.entries.map { it.label },
                selectedIndex = appPrefs.language.ordinal,
                onSelect = { index ->
                    AppPrefs.update { it.copy(language = AppLanguage.entries[index]) }
                },
            ),
            SettingRow.Note(
                id = "general.language.note",
                text = tr(
                    "切换即时生效，不用重启。已翻译：底栏、设置列表与主要子页、" +
                        "搜索与歌单主流程；未翻译处回退中文，不会空白。",
                    "Applies instantly, no restart needed. Translated: bottom bar, " +
                        "settings list and main subpages, search and library flows; " +
                        "untranslated text falls back to Chinese.",
                ),
            ),
            SettingRow.Title(id = "general.feedback.title", text = "反馈"),
            SettingRow.Toggle(
                id = "general.haptics.toggle",
                title = "震动反馈",
                hint = "点按、切换等操作时的触感反馈；关掉后全 App 不再震动",
                checked = hapticsEnabled,
                onChange = { value ->
                    hapticsEnabled = value
                    prefs.edit().putBoolean("haptics_enabled", value).apply()
                },
            ),
            SettingRow.Title(id = "general.list.title", text = "歌曲列表与搜索习惯"),
            SettingRow.Info(
                id = "general.platform.info",
                label = "当前音源平台",
                value = state.platform,
            ),
            SettingRow.Note(
                id = "general.platform.note",
                text = "当前平台「${state.platform}」：${state.platformNote}",
            ),
            SettingRow.Note(
                id = "general.search.note",
                text = "搜索平台在搜索页切换；搜索历史随「缓存设置 → 清理缓存」一并清除。",
            ),
            SettingRow.Action(
                id = "general.cache.action",
                action = SettingAction(
                    label = "去缓存设置",
                    onClick = { onNavigate(SettingsPage.CACHE) },
                ),
            ),
        ),
    )
}

@Composable
private fun ThemePage() {
    SettingRows(
        listOf(
            SettingRow.Title(id = "theme.appearance.title", text = "背景图与自定义颜色"),
            SettingRow.Custom(id = "theme.appearance.custom") {
                AppearanceSettingsSection(part = AppearancePart.THEME)
            },
            SettingRow.Title(id = "theme.mode.title", text = "主题模式"),
        ),
    )
}

@Composable
private fun InterfacePage(onNavigate: (SettingsPage) -> Unit, externalPages: SettingsExternalPages) {
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()

    SettingRows(
        listOf(
            SettingRow.Title(
                id = "interface.greeting.title",
                text = tr("首页问候", "Home greeting"),
            ),
            SettingRow.Custom(id = "interface.greeting.custom") {
                externalPages.greetingSection()
            },
            SettingRow.Title(id = "interface.font.title", text = tr("字体", "Font")),
            SettingRow.Custom(id = "interface.font.custom") { FontSettingsSection() },
            // 底栏三项只换载体：文案/默认值/行为逐字不变，底栏本体零触碰
            SettingRow.Title(
                id = "interface.bottombar.title",
                text = tr("底栏样式", "Bottom bar"),
            ),
            SettingRow.Segmented(
                id = "interface.bottombar.style",
                options = BottomBarStyle.entries.map { it.label },
                selectedIndex = appPrefs.bottomBarStyle.ordinal,
                onSelect = { index ->
                    AppPrefs.update { it.copy(bottomBarStyle = BottomBarStyle.entries[index]) }
                },
            ),
            SettingRow.Toggle(
                id = "interface.bottombar.labels",
                title = tr("底栏文字标签", "Bottom bar labels"),
                hint = tr("关掉只剩图标，底栏更矮", "Icons only when off"),
                checked = appPrefs.bottomBarLabels,
                onChange = { value -> AppPrefs.update { it.copy(bottomBarLabels = value) } },
            ),
            SettingRow.Toggle(
                id = "interface.miniplayer.toggle",
                title = tr("迷你播放器", "Mini player"),
                hint = "有播放队列时悬浮在底栏上方，点按进播放页；关掉后从通知栏进播放页",
                checked = appPrefs.miniPlayerEnabled,
                onChange = { value -> AppPrefs.update { it.copy(miniPlayerEnabled = value) } },
            ),
            SettingRow.Title(
                id = "interface.back.title",
                text = tr("返回与手势", "Back & gestures"),
            ),
            SettingRow.Toggle(
                id = "interface.back.tolist",
                title = "设置子页返回先回列表",
                hint = "开：在设置子页按返回先回设置列表；关：直接退出设置页。" +
                    "系统返回手势/按键本身由系统决定，这里只管 App 内的返回层级",
                checked = appPrefs.settingsBackToList,
                onChange = { value -> AppPrefs.update { it.copy(settingsBackToList = value) } },
            ),
            SettingRow.Toggle(
                id = "interface.back.retap",
                title = "重按当前 Tab 回根页面",
                hint = "在二级页重按底部当前 Tab，弹回该 Tab 的根页面",
                checked = appPrefs.retapTabToRoot,
                onChange = { value -> AppPrefs.update { it.copy(retapTabToRoot = value) } },
            ),
            SettingRow.Note(
                id = "interface.back.note.swipe",
                text = "播放页横滑切歌已按你的要求移除（与左右浏览歌词冲突），" +
                    "不提供开关；迷你播放器横滑切歌、队列左滑删除保持原样。",
            ),
            SettingRow.Note(
                id = "interface.back.note.gesture",
                text = "摇一摇切歌、前置摄像头隔空挥手切歌在单独一页，两个开关默认关；" +
                    "摄像头权限只在你打开隔空挥手开关时才申请。",
            ),
            SettingRow.Action(
                id = "interface.gesture.action",
                action = SettingAction(
                    label = "去摇一摇与手势切歌",
                    onClick = { onNavigate(SettingsPage.GESTURE_SKIP) },
                ),
            ),
            SettingRow.Title(
                id = "interface.appearance.title",
                text = tr("外观", "Appearance"),
            ),
            SettingRow.Action(
                id = "interface.theme.action",
                action = SettingAction(
                    label = "去主题与背景调节",
                    onClick = { onNavigate(SettingsPage.THEME) },
                ),
            ),
        ),
    )
}

// ---------------------------------------------------------------- 播放与歌词

@Composable
private fun PlaybackPage(state: SettingsUiState, viewModel: SettingsViewModel, externalPages: SettingsExternalPages) {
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

@Composable
private fun PlayerPage() {
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    SettingRows(
        listOf(
            SettingRow.Title(id = "player.cover.title", text = "封面与频谱"),
            SettingRow.Custom(id = "player.cover.custom") {
                AppearanceSettingsSection(part = AppearancePart.PLAYER)
            },
            SettingRow.Title(id = "player.info.title", text = "歌曲信息、进度与迷你播放器"),
            SettingRow.Toggle(
                id = "player.miniplayer.toggle",
                title = "迷你播放器",
                hint = "有播放队列时悬浮在底栏上方，点按进播放页（与界面设置里同一开关）",
                checked = appPrefs.miniPlayerEnabled,
                onChange = { value -> AppPrefs.update { it.copy(miniPlayerEnabled = value) } },
            ),
            SettingRow.Custom(id = "player.minilyric.custom") { MiniPlayerLyricToggleRow() },
        ),
    )
}

@Composable
private fun LyricAppPage(onNavigate: (SettingsPage) -> Unit) {
    // 歌词显示大板块（内容与交互/字号与排版/当前行位置/歌词动效/歌词顺序与启用/时间偏移说明）自带小节标题，
    // 整段在 LyricAppearanceSettingsSection 内；校准与桌面歌词接在其下方
    SettingRows(
        listOf(
            SettingRow.Custom(id = "lyricapp.section.custom") {
                LyricAppearanceSettingsSection()
            },
            SettingRow.Title(id = "lyricapp.calibration.title", text = "歌词校准"),
            SettingRow.Custom(id = "lyricapp.calibration.custom") {
                LyricCalibrationSection()
            },
            SettingRow.Title(id = "lyricapp.desktop.title", text = "桌面歌词"),
            SettingRow.Action(
                id = "lyricapp.desktop.action",
                action = SettingAction(
                    label = "去桌面歌词设置",
                    onClick = { onNavigate(SettingsPage.DESKTOP_LYRIC) },
                ),
            ),
        ),
    )
}

@Composable
private fun NotificationPage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onNavigate: (SettingsPage) -> Unit,
) {
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    val lockScreenLyricOn = appPrefs.islandLyricEnabled &&
        state.carLyricMode != CarLyricMode.OFF
    SettingRows(
        listOf(
            SettingRow.Title(id = "notification.bar.title", text = "通知栏"),
            SettingRow.Note(
                id = "notification.bar.note",
                text = "通知栏提供播放控制与当前歌曲信息，样式随系统媒体通知走，未接入自定义操作按钮配置。",
            ),
            SettingRow.Custom(id = "notification.health.custom") {
                NotificationHealthSection()
            },
            SettingRow.Title(id = "notification.bluetooth.title", text = "蓝牙 / 车载歌词推送"),
            SettingRow.Note(
                id = "notification.bluetooth.note",
                text = "把当前歌词行写进蓝牙/车机会话信息。车机和耳机没有歌词栏，只能借标题/副标题栏；" +
                    "到底显不显示、显示哪一栏取决于车机/耳机的协议与固件，" +
                    "本机只能保证写进去且不刷爆蓝牙。通知栏不受影响，仍显示歌名与歌手",
            ),
            SettingRow.Segmented(
                id = "notification.bluetooth.segmented",
                options = CarLyricMode.entries.map { it.label },
                selectedIndex = CarLyricMode.entries.indexOf(state.carLyricMode),
                onSelect = { viewModel.onCarLyricMode(CarLyricMode.entries[it]) },
            ),
            SettingRow.Title(id = "notification.system.title", text = "系统联动（歌词推送）"),
            SettingRow.Toggle(
                id = "notification.lyricon.toggle",
                title = "Lyricon（词幕）歌词推送",
                hint = "按官方 Provider 协议推送整首歌词（行/逐字/翻译）+ 进度。" +
                    "显示需要你装 Lyricon 并在 LSPosed 启用其模块（作用域：系统界面）；" +
                    "没装时推送无副作用。需要 Android 8.1+",
                checked = appPrefs.lyriconEnabled,
                onChange = { value -> AppPrefs.update { it.copy(lyriconEnabled = value) } },
            ),
            SettingRow.Toggle(
                id = "notification.island.toggle",
                title = "音乐上岛（流体云 / 锁屏歌词）",
                hint = "把整首 LRC 按 lyricInfo 协议写进媒体会话，供 ColorOS 等系统" +
                    "流体云/锁屏歌词读取。是否真的上岛取决于系统版本与白名单，" +
                    "本机只能保证按协议写进去",
                checked = appPrefs.islandLyricEnabled,
                onChange = { value -> AppPrefs.update { it.copy(islandLyricEnabled = value) } },
            ),
            SettingRow.Action(
                id = "notification.desktop.action",
                action = SettingAction(
                    label = "桌面悬浮歌词去「桌面歌词设置」",
                    onClick = { onNavigate(SettingsPage.DESKTOP_LYRIC) },
                ),
            ),
            SettingRow.Title(id = "notification.lockscreen.title", text = "锁屏歌词"),
            SettingRow.Info(
                id = "notification.island.info",
                label = "上岛通道（lyricInfo）",
                value = "未开启",
                altValue = "已开启",
                useAlt = appPrefs.islandLyricEnabled,
            ),
            SettingRow.Info(
                id = "notification.subtitle.info",
                label = "副标题借栏（当前行）",
                value = when (state.carLyricMode) {
                    CarLyricMode.OFF -> "未开启"
                    CarLyricMode.TITLE -> "歌词作标题（锁屏标题显示歌词行）"
                    CarLyricMode.SUBTITLE -> "歌词作副标题（锁屏副标题显示歌词行）"
                },
            ),
            SettingRow.Toggle(
                id = "notification.lockscreen.toggle",
                title = "开启锁屏歌词（两条通道一起开）",
                hint = "同时打开上岛推送 + 副标题借栏；关掉则两条一起关。" +
                    "单独调某一条用上面的开关/选项。锁屏播控本身的状态见上方「锁屏 / 状态栏播控状态」",
                checked = lockScreenLyricOn,
                onChange = { on ->
                    AppPrefs.update { it.copy(islandLyricEnabled = on) }
                    viewModel.onCarLyricMode(
                        CarLyricMode.SUBTITLE.takeIf { on } ?: CarLyricMode.OFF,
                    )
                },
            ),
        ),
    )
}

/** 锁屏/状态栏播控的真实状态与引导：权限被拒、渠道被关低/关死、电池优化杀后台，任何一项都会让「歌在放、锁屏没播控」，
 * 且程序都改不了（渠道重要性只有用户能改），只能如实展示 + 跳系统设置。 */
@Composable
private fun NotificationHealthSection() {
    val context = LocalContext.current
    var refreshTick by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            (event == Lifecycle.Event.ON_RESUME).takeIf { it }?.let { _ -> refreshTick++ }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { refreshTick++ }

    // refreshTick 变化即重读系统状态（纯本地查询，零网络零重活）
    val health = remember(refreshTick) { readNotificationHealth(context) }
    // 国产 ROM 的自启动/后台开关没有统一入口、程序读不到也改不了：
    // 按厂商如实告诉用户去哪儿开什么，并给应用详情的直达入口
    val romGuide = remember { RomBackgroundGuide.forManufacturer(Build.MANUFACTURER) }

    SettingRows(
        listOf(
            SettingRow.Title(id = "health.title", text = "锁屏 / 状态栏播控状态"),
            SettingRow.Info(
                id = "health.permission.info",
                label = "通知权限",
                value = when {
                    health.permissionGranted && health.notificationsEnabled -> "已允许"
                    !health.permissionGranted -> "未允许（锁屏与状态栏都不会显示）"
                    else -> "系统里已关闭本应用通知"
                },
            ),
            SettingRow.Info(
                id = "health.channel.info",
                label = "「播放控制」渠道",
                value = when (health.channelImportance) {
                    null -> "尚未创建（播放一次后生成）"
                    NotificationManager.IMPORTANCE_NONE -> "已被关成「无」，程序改不回来"
                    NotificationManager.IMPORTANCE_MIN,
                    NotificationManager.IMPORTANCE_LOW,
                    -> "被关低，锁屏/状态栏可能不显示"
                    else -> "正常"
                },
            ),
            SettingRow.Info(
                id = "health.lockscreen.info",
                label = "锁屏显示",
                value = when (health.lockscreenVisibility) {
                    null -> "渠道尚未创建（播放一次后生成）"
                    Notification.VISIBILITY_PUBLIC -> "正常，锁屏可见播控"
                    Notification.VISIBILITY_PRIVATE -> "被设为隐藏敏感内容，锁屏可能只显示图标"
                    Notification.VISIBILITY_SECRET -> "被设为锁屏不显示，程序改不回来"
                    else -> "正常"
                },
            ),
            SettingRow.Info(
                id = "health.battery.info",
                label = "后台运行（电池优化）",
                value = "受电池优化限制，息屏可能被杀后台",
                altValue = "已放行，息屏不易被杀",
                useAlt = health.ignoringBatteryOptimizations,
            ),
            SettingRow.Action(
                id = "health.permission.action",
                action = SettingAction(
                    label = "请求通知权限",
                    onClick = {
                        permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    },
                ),
                visible = !health.permissionGranted &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
            ),
            SettingRow.Action(
                id = "health.notifications.action",
                action = SettingAction(
                    label = "去系统设置打开通知（并允许锁屏显示）",
                    onClick = { openAppNotificationSettings(context) },
                ),
                visible = !health.notificationsEnabled || !health.permissionGranted,
            ),
            SettingRow.Action(
                id = "health.channel.action",
                action = SettingAction(
                    label = "去把「播放控制」渠道调回默认重要性",
                    onClick = { openChannelNotificationSettings(context) },
                ),
                visible = health.channelImportance != null &&
                    health.channelImportance < NotificationManager.IMPORTANCE_DEFAULT,
            ),
            SettingRow.Action(
                id = "health.battery.action",
                action = SettingAction(
                    label = "允许后台运行（忽略电池优化）",
                    onClick = { requestIgnoreBatteryOptimizations(context) },
                ),
                visible = !health.ignoringBatteryOptimizations,
            ),
            SettingRow.Note(
                id = "health.rom.note",
                text = (romGuide.vendorLabel?.let { "本机是 $it 系统。" } ?: "") +
                    romGuide.instruction,
            ),
            SettingRow.Action(
                id = "health.details.action",
                action = SettingAction(
                    label = "打开系统应用详情（手动开自启动 / 后台运行）",
                    onClick = { openAppDetailsSettings(context) },
                ),
            ),
        ),
    )
}

private fun openAppDetailsSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    )
    runCatching { context.startActivity(intent) }
}

private data class NotificationHealth(
    val permissionGranted: Boolean,
    val notificationsEnabled: Boolean,
    val channelImportance: Int?,
    val lockscreenVisibility: Int?,
    val ignoringBatteryOptimizations: Boolean,
)

private fun readNotificationHealth(context: Context): NotificationHealth {
    val permissionGranted =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
    val manager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    return NotificationHealth(
        permissionGranted = permissionGranted,
        notificationsEnabled = manager?.areNotificationsEnabled() ?: false,
        channelImportance = ChannelGuard.importanceOf(
            context,
            YieyuMediaNotificationProvider.CHANNEL_ID,
        ),
        lockscreenVisibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager?.getNotificationChannel(
                YieyuMediaNotificationProvider.CHANNEL_ID,
            )?.lockscreenVisibility
        } else {
            null
        },
        ignoringBatteryOptimizations =
            power?.isIgnoringBatteryOptimizations(context.packageName) ?: false,
    )
}

private fun openAppNotificationSettings(context: Context) {
    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    } else {
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        )
    }
    runCatching { context.startActivity(intent) }
}

private fun openChannelNotificationSettings(context: Context) {
    (Build.VERSION.SDK_INT < Build.VERSION_CODES.O).takeIf { it }?.let { _ ->
        openAppNotificationSettings(context)
        return
    }
    val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .putExtra(
            Settings.EXTRA_CHANNEL_ID,
            YieyuMediaNotificationProvider.CHANNEL_ID,
        )
    runCatching { context.startActivity(intent) }
        .onFailure { openAppNotificationSettings(context) }
}

private fun requestIgnoreBatteryOptimizations(context: Context) {
    // 直接弹系统放行框（需清单声明 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS）；
    // 某些 ROM 拦截时退到电池优化列表页让用户手动找本应用
    val direct = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.fromParts("package", context.packageName, null),
    )
    runCatching { context.startActivity(direct) }.onFailure {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}

// ---------------------------------------------------------------- 账号与音源

@Composable
private fun AccountsPage(state: SettingsUiState) {
    SettingRows(
        listOf(
            SettingRow.Title(id = "accounts.status.title", text = "当前状态"),
            SettingRow.Info(
                id = "accounts.platform.info",
                label = "当前音源平台",
                value = state.platform,
            ),
            SettingRow.Note(
                id = "accounts.anonymous.note",
                text = "默认匿名模式：搜索与播放不登录平台账号。" +
                    "登录解锁 QQ 全量搜索与网易云个人歌单。",
            ),
            SettingRow.Note(
                id = "accounts.platform.note",
                text = "当前平台「${state.platform}」：${state.platformNote}",
            ),
            SettingRow.Title(id = "accounts.login.title", text = "平台登录与凭据管理"),
            SettingRow.Custom(id = "accounts.login.custom") { PlatformAccountsSection() },
        ),
    )
}

@Composable
private fun ResolverPage(state: SettingsUiState, viewModel: SettingsViewModel) {
    val tokens = LocalYieYuTokens.current
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    SettingRows(
        listOf(
            // 总开关：关后内置网关与自定义源脚本不参与解析，个人账号直连不受影响
            SettingRow.Toggle(
                id = "resolver.total.toggle",
                title = "启用第三方解析",
                hint = listOf(
                    "正在使用你填的自定义网关，内置夜雨解析不会覆盖它",
                    "夜雨解析 · 内置服务已启用，打开就能用，不用填地址和密钥",
                )[state.builtInGateway.compareTo(false)],
                checked = appPrefs.thirdPartyResolveEnabled,
                onChange = { value ->
                    AppPrefs.update { it.copy(thirdPartyResolveEnabled = value) }
                },
            ),
            SettingRow.Title(id = "resolver.priority.title", text = "解析优先级"),
            SettingRow.Custom(id = "resolver.priority.custom") {
                ResolvePrioritySection(
                    gatewayContent = { GatewaySettingsSection(state, viewModel) },
                )
            },
            SettingRow.Title(id = "resolver.customsource.title", text = "自定义源脚本"),
            SettingRow.Custom(id = "resolver.customsource.custom") {
                CustomSourceSectionGuard()
            },
            SettingRow.Title(id = "resolver.failure.title", text = "播放失败时怎么办"),
            SettingRow.Custom(id = "resolver.failure.custom") {
                FailurePolicySection(state, viewModel)
            },
            SettingRow.Title(id = "resolver.hotupdate.title", text = "热更新（远程配置）"),
            SettingRow.Info(
                id = "resolver.remoteversion.info",
                label = "配置版本",
                value = "v${state.remoteVersion}",
            ),
            SettingRow.Info(
                id = "resolver.remotechecked.info",
                label = "上次检查",
                value = state.remoteChecked,
            ),
            SettingRow.Note(id = "resolver.remoteurl.note.hot", text = state.remoteUrl),
            SettingRow.Action(
                id = "resolver.refresh.action",
                action = SettingAction(
                    label = "检查更新",
                    onClick = viewModel::refreshRemoteConfig,
                    enabled = !state.refreshingRemote,
                    busy = state.refreshingRemote,
                    busyLabel = "检查中…",
                    style = SettingActionStyle.BUTTON,
                ),
            ),
            SettingRow.Message(
                id = "resolver.remote.message",
                state = state,
                anchor = SettingsMessageAnchor.REMOTE,
            ),
            SettingRow.Custom(id = "resolver.remotenote.custom") {
                state.remoteNote?.takeIf { it.isNotBlank() }?.let { note ->
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.accent,
                    )
                }
            },
        ),
    )
}

/** 夜雨解析设置展开区：内置服务直接用，自定义网关可选。 */
@Composable
private fun GatewaySettingsSection(state: SettingsUiState, viewModel: SettingsViewModel) {
    val tokens = LocalYieYuTokens.current
    SettingRows(
        listOf(
            SettingRow.Title(id = "resolver.service.title", text = "夜雨解析 · 内置服务"),
            // 密码/地址字段走 Custom：显隐状态有安全语义，不进描述符压扁
            SettingRow.Custom(id = "resolver.baseurl.custom") {
                SettingsTechField(
                    label = "API URL（自定义网关可选）",
                    value = state.baseUrl,
                    placeholder = "内置服务不用填，自定义网关再填",
                    onChange = viewModel::onBaseUrl,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Next,
                    ),
                )
            },
            SettingRow.Note(
                id = "resolver.local.note",
                text = listOf(
                    "正在使用你填的自定义网关，内置夜雨解析不会覆盖它。",
                    "内置夜雨解析已启用，打开就能用；想用自己的网关再填下面地址和密钥。",
                )[state.builtInGateway.compareTo(false)],
            ),
            SettingRow.Custom(id = "resolver.allowhttp.custom") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "ALLOW_HTTP（允许明文 http）",
                        style = MaterialTheme.typography.labelMedium,
                        color = tokens.onBackgroundVariant,
                        modifier = Modifier.weight(1f),
                    )
                    CapsuleSwitch(
                        checked = state.allowCleartext,
                        onCheckedChange = viewModel::onAllowCleartext,
                    )
                }
            },
            SettingRow.Custom(id = "resolver.scriptprivate.custom") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "允许脚本访问局域网",
                        style = MaterialTheme.typography.labelMedium,
                        color = tokens.onBackgroundVariant,
                        modifier = Modifier.weight(1f),
                    )
                    CapsuleSwitch(
                        checked = state.allowScriptPrivateNetwork,
                        onCheckedChange = viewModel::onAllowScriptPrivateNetwork,
                    )
                }
            },
            SettingRow.Note(
                id = "resolver.scriptprivate.note",
                text = "默认关：导入的自定义源脚本不能访问路由器、NAS 和本机服务。" +
                    "用本地网关（如 Termux 解析）时再打开。",
                altText = "已打开：脚本能访问本地/局域网地址，只导入你信任的脚本。",
                useAlt = state.allowScriptPrivateNetwork,
            ),
            SettingRow.Note(
                id = "resolver.cleartext.note",
                text = "内置夜雨解析地址自动放行。这个开关只管其他公网 http；" +
                    "本地/局域网网关也不用开。只有其他公网地址没有 https、" +
                    "只有 http 时才需要打开（明文直链可能被替换，所以默认关）。",
                altText = "已打开：其他公网 http 地址和明文直链也能连。注意公网 http 不加密，" +
                    "直链可能被中间人替换；只用内置或本地网关的话可以关掉。",
                useAlt = state.allowCleartext,
            ),
            SettingRow.Custom(id = "resolver.apikey.custom") {
                SettingsTechField(
                    label = "API_KEY（自定义网关密钥）",
                    value = state.apiKey,
                    placeholder = "内置服务不用填，自定义网关再填",
                    onChange = viewModel::onApiKey,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Next,
                    ),
                    isPassword = true,
                )
            },
            SettingRow.Custom(id = "resolver.cardkey.custom") {
                SettingsTechField(
                    label = "夜雨解析卡密（自定义网关要求卡密时填）",
                    value = state.gatewayCardKey,
                    placeholder = "内置服务不用填，自定义网关再填",
                    onChange = viewModel::onGatewayCardKey,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Next,
                    ),
                    isPassword = true,
                )
            },
            SettingRow.Note(
                id = "resolver.cardkey.note",
                text = "卡密加密存本机，只发给自定义网关；留空用 API_KEY。",
            ),
            SettingRow.Note(
                id = "resolver.platform.note",
                text = "当前平台「${state.platform}」：${state.platformNote}",
            ),
            SettingRow.Custom(id = "resolver.keyheader.custom") {
                SettingsTechField(
                    label = "KEY_HEADER（自建 LX 网关用）",
                    value = state.keyHeader,
                    placeholder = RemoteApiSettings.DEFAULT_KEY_HEADER,
                    onChange = viewModel::onKeyHeader,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Done,
                    ),
                )
            },
            SettingRow.Custom(id = "resolver.keyinquery.custom") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "KEY_IN_QUERY",
                        style = MaterialTheme.typography.labelMedium,
                        color = tokens.onBackgroundVariant,
                        modifier = Modifier.weight(1f),
                    )
                    CapsuleSwitch(
                        checked = state.keyInQuery,
                        onCheckedChange = viewModel::onKeyInQuery,
                    )
                }
            },
            SettingRow.Note(
                id = "resolver.key.note",
                text = "密钥两种送法二选一：默认请求头，打开 KEY_IN_QUERY 改走 ?key=。",
            ),
            SettingRow.Actions(
                id = "resolver.actions",
                actions = listOf(
                    SettingAction(
                        label = "应用",
                        onClick = viewModel::save,
                        enabled = !state.testingConnection,
                        style = SettingActionStyle.BUTTON,
                    ),
                    SettingAction(
                        label = "连接测试",
                        onClick = viewModel::testConnection,
                        enabled = !state.testingConnection,
                        busy = state.testingConnection,
                        busyLabel = "测试中…",
                    ),
                    SettingAction(
                        label = "恢复默认",
                        onClick = viewModel::resetApi,
                        enabled = !state.testingConnection,
                    ),
                ),
            ),
            SettingRow.Message(
                id = "resolver.api.message",
                state = state,
                anchor = SettingsMessageAnchor.API,
            ),
        ),
    )
}

// ---------------------------------------------------------------- 音乐库与存储

/** 失败三步小节（入口骨架，视觉细节待预览确认后协调者再调）：大分区「账号与音源」→ 子页「第三方解析服务」→
 * 本小节。 */
@Composable
private fun FailurePolicySection(state: SettingsUiState, viewModel: SettingsViewModel) {
    val policy = state.failurePolicy.normalized()
    policy.order.forEachIndexed { index, step ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                SettingsToggleRow(
                    title = "${index + 1}. ${step.label}",
                    hint = step.hint,
                    checked = step !in policy.disabled,
                    onChange = { enabled ->
                        viewModel.onFailurePolicy(policy.withEnabled(step, enabled))
                    },
                )
            }
            TextButton(
                onClick = { viewModel.onFailurePolicy(policy.moveUp(step)) },
                enabled = index > 0,
            ) { Text("上移") }
        }
    }
}

/** 自定义源小节的入口兜底：注入/类加载异常只降级这一小节并给重试，不拖垮整个解析页。 */
@Composable
private fun CustomSourceSectionGuard() {
    var attempt by remember { mutableStateOf(0) }
    val context = LocalContext.current
    val error = remember(attempt) {
        try {
            EntryPointAccessors.fromApplication(
                context.applicationContext,
                CustomSourceEntryPoint::class.java,
            ).customSourceStore()
            null
        } catch (e: Exception) {
            settingsErrorMessage(
                "自定义音源暂时打不开，点重试再试；上面的夜雨解析与优先级不受影响。",
                e,
            )
        } catch (e: LinkageError) {
            settingsErrorMessage(
                "自定义音源暂时打不开，点重试再试；上面的夜雨解析与优先级不受影响。",
                e,
            )
        }
    }
    SettingRows(
        listOf(
            SettingRow.Note(
                id = "customsource.error.note",
                text = error.orEmpty(),
                visible = error != null,
            ),
            SettingRow.Action(
                id = "customsource.retry.action",
                action = SettingAction(label = "重试", onClick = { attempt++ }),
                visible = error != null,
            ),
            SettingRow.Custom(
                id = "customsource.page.custom",
                visible = error == null,
            ) { CustomSourceSettingsPage() },
        ),
    )
}

/** 解析优先级：三通道拖拽排序 + 各自开关，松手落盘（AppPrefs.resolveOrder），
 * 下一首解析立即按新顺序走。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResolvePrioritySection(
    gatewayContent: @Composable () -> Unit,
) {
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current
    val density = LocalDensity.current
    val gapPx = with(density) { 8.dp.toPx() }
    val fallbackRowPx = with(density) { 96.dp.toPx() }

    // 拖拽期状态用显式 State 持有：手势回调在 pointerInput 里读
    // .value 永远是最新值，不被组合期捕获的旧值坑
    // 默认展开夜雨解析：第一屏就看到内置服务与自定义网关字段，不藏在按钮后面
    val expandedState = remember { mutableStateOf<ResolveChannel?>(ResolveChannel.GATEWAY) }
    val draggingState = remember { mutableStateOf<ResolveChannel?>(null) }
    val dragOffsetState = remember { mutableFloatStateOf(0f) }
    val previewOrderState = remember { mutableStateOf(appPrefs.resolveOrder) }
    val rowHeights = remember { mutableStateMapOf<ResolveChannel, Int>() }

    val dragging = draggingState.value
    val displayOrder = previewOrderState.value.takeIf { dragging != null } ?: appPrefs.resolveOrder
    fun rowHeightPx(channel: ResolveChannel): Float =
        rowHeights[channel]?.toFloat() ?: fallbackRowPx
    // 各槽位顶（按展示序累计行高 + 间距）
    val slotTops = displayOrder.runningFold(0f) { acc, channel ->
        acc + rowHeightPx(channel) + gapPx
    }.dropLast(1)
    val totalHeightPx = displayOrder.sumOf { rowHeightPx(it).toDouble() }.toFloat() +
        gapPx * (displayOrder.size - 1).coerceAtLeast(0)
    val measured = rowHeights.size >= displayOrder.size

    SettingsNote(
        "按住左侧手柄上下拖动排序，松手保存；开关关掉的通道会被跳过。" +
            "默认顺序下能用的打头（QQ/酷狗/汽水/哔哩/JOOX 直连第一，" +
            "网易云/酷我网关第一），不行串行换网关、再换自定义音源脚本；" +
            "你排过序后就按你排的串行来，成功即停（想让脚本打头就拖它到第一）。" +
            "拖回默认顺序即恢复默认链。" +
            "下载走直连优先、网关兜底，不受这里排序影响。",
    )
    Box(
        Modifier.fillMaxWidth()
            .height(with(density) { totalHeightPx.toDp() }),
    ) {
        displayOrder.forEachIndexed { index, channel ->
            key(channel) {
                val isDragging = dragging == channel
                val animatedTop by animateFloatAsState(
                    targetValue = slotTops[index],
                    animationSpec = tween(durationMillis = 180),
                    label = "resolveSlotTop",
                )
                // 拖动行跟手走原始偏移；邻行动画让位；首帧未量高前
                // 直接落槽位，不播一段无意义的入场滑动
                val topPx = when {
                    isDragging -> slotTops[index] + dragOffsetState.floatValue
                    measured -> animatedTop
                    else -> slotTops[index]
                }
                val meta = resolveChannelMeta(channel)
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .offset { IntOffset(0, topPx.roundToInt()) }
                        .zIndex(1f.takeIf { isDragging } ?: 0f)
                        .onSizeChanged { rowHeights[channel] = it.height }
                        .background(
                            tokens.glassTint.copy(
                                alpha = maxOf(
                                    tokens.glassAlpha,
                                    0.72f.takeIf { isDragging } ?: 0.38f,
                                ),
                            ),
                            YieYuShapes.medium,
                        )
                        .border(
                            width = 1.dp,
                            color = tokens.accent.takeIf { isDragging } ?: tokens.glassBorder,
                            shape = YieYuShapes.medium,
                        )
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 拖动手柄：六点抓握区，整行高可拖
                    Box(
                        modifier = Modifier.size(width = 36.dp, height = 48.dp)
                            .semantics {
                                contentDescription = "拖动排序：${meta.title}，当前第 ${index + 1} 位"
                            }
                            .pointerInput(channel) {
                                detectVerticalDragGestures(
                                    onDragStart = {
                                        previewOrderState.value = AppPrefs.state.value.resolveOrder
                                        dragOffsetState.floatValue = 0f
                                        draggingState.value = channel
                                    },
                                    onVerticalDrag = { change, dragAmount ->
                                        change.consume()
                                        var offset = dragOffsetState.floatValue + dragAmount
                                        val order = previewOrderState.value.toMutableList()
                                        var from = order.indexOf(channel)
                                        // 越过邻行中线就交换预览序，并扣掉
                                        // 邻行占位，拖动行始终贴在手指下
                                        while (from < order.lastIndex &&
                                            offset > (rowHeightPx(order[from + 1]) + gapPx) / 2f
                                        ) {
                                            val neighbor = rowHeightPx(order[from + 1]) + gapPx
                                            order[from] = order[from + 1]
                                            order[from + 1] = channel
                                            offset -= neighbor
                                            from++
                                        }
                                        while (from > 0 &&
                                            offset < -(rowHeightPx(order[from - 1]) + gapPx) / 2f
                                        ) {
                                            val neighbor = rowHeightPx(order[from - 1]) + gapPx
                                            order[from] = order[from - 1]
                                            order[from - 1] = channel
                                            offset += neighbor
                                            from--
                                        }
                                        // 钳在列表范围内，不拖出槽位区
                                        val topLimit = order.take(from)
                                            .sumOf { (rowHeightPx(it) + gapPx).toDouble() }
                                            .toFloat()
                                        val bottomLimit = order.drop(from + 1)
                                            .sumOf { (rowHeightPx(it) + gapPx).toDouble() }
                                            .toFloat()
                                        dragOffsetState.floatValue =
                                            offset.coerceIn(-topLimit, bottomLimit)
                                        previewOrderState.value = order
                                    },
                                    onDragEnd = {
                                        val order = previewOrderState.value
                                        draggingState.value = null
                                        dragOffsetState.floatValue = 0f
                                        (order != AppPrefs.state.value.resolveOrder).takeIf { it }?.let { _ ->
                                            AppPrefs.update { prefs ->
                                                prefs.copy(resolveOrder = order)
                                            }
                                        }
                                    },
                                    onDragCancel = {
                                        draggingState.value = null
                                        dragOffsetState.floatValue = 0f
                                        previewOrderState.value = AppPrefs.state.value.resolveOrder
                                    },
                                )
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            repeat(3) {
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    repeat(2) {
                                        Box(
                                            Modifier.size(4.dp)
                                                .background(
                                                    tokens.accent
                                                        .takeIf { isDragging }
                                                        ?: tokens.onBackgroundVariant,
                                                    CircleShape,
                                                ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${index + 1}. ${meta.title}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.onBackground,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(top = 4.dp),
                        ) {
                            meta.platforms.forEach { platform ->
                                Text(
                                    text = platform,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tokens.onBackgroundVariant,
                                    modifier = Modifier
                                        .background(
                                            tokens.glassTint.copy(alpha = 0.35f),
                                            YieYuShapes.pill,
                                        )
                                        .border(1.dp, tokens.glassBorder, YieYuShapes.pill)
                                        .padding(horizontal = 6.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                    // 上下移：无障碍备选，不拖也能排
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        TextButton(
                            onClick = {
                                AppPrefs.update { prefs ->
                                    val order = prefs.resolveOrder.toMutableList()
                                    val i = order.indexOf(channel)
                                    (i > 0).takeIf { it }?.let { _ ->
                                        order[i] = order[i - 1]
                                        order[i - 1] = channel
                                    }
                                    prefs.copy(resolveOrder = order)
                                }
                            },
                            enabled = index > 0 && dragging == null,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.semantics {
                                contentDescription = "上移：${meta.title}"
                            },
                        ) { Text("上移") }
                        TextButton(
                            onClick = {
                                AppPrefs.update { prefs ->
                                    val order = prefs.resolveOrder.toMutableList()
                                    val i = order.indexOf(channel)
                                    (i in 0 until order.lastIndex).takeIf { it }?.let { _ ->
                                        order[i] = order[i + 1]
                                        order[i + 1] = channel
                                    }
                                    prefs.copy(resolveOrder = order)
                                }
                            },
                            enabled = index < displayOrder.lastIndex && dragging == null,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.semantics {
                                contentDescription = "下移：${meta.title}"
                            },
                        ) { Text("下移") }
                    }
                    // 脚本设置展开（网关/自定义源行）：面板在列表下方展开
                    when (channel) {
                        ResolveChannel.DIRECT -> Unit
                        else -> TextButton(
                            onClick = {
                                expandedState.value = when (expandedState.value) {
                                    channel -> null
                                    else -> channel
                                }
                            },
                            contentPadding = PaddingValues(
                                horizontal = 6.dp, vertical = 0.dp,
                            ),
                        ) {
                            Text(
                                resolveExpandButtonLabel(
                                    channel,
                                    expanded = expandedState.value == channel,
                                ),
                            )
                        }
                    }
                    CapsuleSwitch(
                        checked = channel !in appPrefs.resolveDisabled,
                        onCheckedChange = { enabled ->
                            AppPrefs.update { prefs ->
                                prefs.copy(
                                    resolveDisabled =
                                        (prefs.resolveDisabled - channel)
                                            .takeIf { enabled }
                                            ?: (prefs.resolveDisabled + channel),
                                )
                            }
                        },
                    )
                }
            }
        }
    }
    // 展开面板：网关字段 / 自定义源口径（导入入口在下方小节，不重复）
    when (expandedState.value) {
        ResolveChannel.GATEWAY -> gatewayContent()
        ResolveChannel.CUSTOM -> SettingsNote(
            "脚本设置：导入不限、最多同时启用 5 个；多脚本按下方列表优先级" +
                "串行逐个试，成功即停、不并发竞速；沙箱只许联网，" +
                "碰不到账号、文件与设置。导入与开关在下方「自定义源脚本」小节。",
        )
        else -> Unit
    }
    (appPrefs.resolveDisabled.size >= ResolveChannel.entries.size).takeIf { it }?.let { _ ->
        Text(
            text = ALL_RESOLVE_CHANNELS_OFF_WARNING,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

/** 三通道全关警告：在线歌取不到链是必然结果，当场明说，不让用户对着放不出的歌猜 */
internal const val ALL_RESOLVE_CHANNELS_OFF_WARNING: String =
    "三个解析通道都关了：在线歌曲取不到播放地址（本地/已下载歌曲不受影响）。" +
        "至少打开一个通道才能播在线歌。"

/** 展开按钮名按通道说全：网关行展开的是自定义网关字段，不叫「脚本设置」 */
fun resolveExpandButtonLabel(channel: ResolveChannel, expanded: Boolean): String {
    val labels = when (channel) {
        ResolveChannel.GATEWAY -> listOf("自定义网关 · 展开", "自定义网关 · 收起")
        ResolveChannel.CUSTOM -> listOf("脚本设置 · 展开", "脚本设置 · 收起")
        ResolveChannel.DIRECT -> listOf("直连设置 · 展开", "直连设置 · 收起")
    }
    return labels[expanded.compareTo(false)]
}

/** 解析通道条目文案：标题/说明/平台标注与真实支持对齐，不编造 */
private data class ResolveChannelMeta(
    val title: String,
    val platforms: List<String>,
)

private fun resolveChannelMeta(channel: ResolveChannel): ResolveChannelMeta =
    when (channel) {
        ResolveChannel.DIRECT -> ResolveChannelMeta(
            title = "个人登录直连",
            platforms = listOf("QQ音乐", "酷狗", "哔哩哔哩", "汽水", "JOOX"),
        )
        ResolveChannel.GATEWAY -> ResolveChannelMeta(
            title = "夜雨解析",
            platforms = listOf("网易云", "酷我", "酷狗"),
        )
        ResolveChannel.CUSTOM -> ResolveChannelMeta(
            title = "自定义源脚本",
            platforms = listOf("wy 网易云", "tx QQ", "kg 酷狗", "kw 酷我"),
        )
    }

@Composable
private fun LocalMusicPage(onNavigate: (SettingsPage) -> Unit) {
    val context = LocalContext.current
    val viewModel: LocalMusicViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    val visible = viewModel.visibleSongs(appPrefs.localMinDurationSec, appPrefs.localLosslessOnly)

    val dirPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        uri?.let { uri -> viewModel.scanDirectory(uri) }
    }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        uri?.let { uri -> viewModel.openFile(uri) }
    }

    SettingRows(
        listOf(
            SettingRow.Title(
                id = "local.scan.title",
                text = tr("扫描目录", "Scan folder"),
            ),
            SettingRow.Note(
                id = "local.scan.note",
                text = "只扫你亲手授权的这一个目录（系统目录选择器，持久授权），" +
                    "不申请存储权限、不扫全盘媒体库、不碰授权目录之外的文件。" +
                    "扫描读标题/歌手/专辑/时长/内嵌封面，结果缓存，重启不用重扫。",
            ),
            SettingRow.Info(
                id = "local.dir.info",
                label = "当前目录",
                value = state.dirLabel ?: "还没有选择",
            ),
            SettingRow.Actions(
                id = "local.dir.actions",
                actions = listOf(
                    SettingAction(
                        label = when {
                            state.scanning -> "扫描中…"
                            state.dirLabel == null -> "选择目录并扫描"
                            else -> "更换目录"
                        },
                        onClick = {
                            launchFilePicker(
                                onMissingPicker = {
                                    Toast.makeText(
                                        context,
                                        "这台设备没有可用的目录选择器",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                },
                            ) { dirPicker.launch(null) }
                        },
                        enabled = !state.scanning,
                        style = SettingActionStyle.BUTTON,
                    ),
                    SettingAction(
                        label = "重新扫描",
                        onClick = viewModel::rescan,
                        visible = state.dirLabel != null,
                        enabled = !state.scanning,
                    ),
                    SettingAction(
                        label = "取消授权",
                        onClick = viewModel::clearDirectory,
                        visible = state.dirLabel != null,
                    ),
                ),
            ),
            SettingRow.Busy(
                id = "local.scanning.busy",
                text = "正在扫描音频文件…",
                visible = state.scanning,
                spinnerSize = 14.dp,
                strokeWidth = 2.dp,
                spacerWidth = 6.dp,
                colored = false,
            ),
            SettingRow.Title(id = "local.filter.title", text = tr("过滤", "Filters")),
            SettingRow.Label(id = "local.minduration.label", text = "最短时长", colored = false),
            SettingRow.Segmented(
                id = "local.minduration.segmented",
                options = listOf("不限", "30 秒", "60 秒"),
                selectedIndex = listOf(0, 30, 60).indexOf(appPrefs.localMinDurationSec)
                    .coerceAtLeast(0),
                onSelect = { index ->
                    AppPrefs.update {
                        it.copy(localMinDurationSec = listOf(0, 30, 60)[index])
                    }
                },
            ),
            SettingRow.Toggle(
                id = "local.lossless.toggle",
                title = "仅无损格式",
                hint = "只显示 flac/wav/ape/alac/dsd/aiff；过滤即时生效，不用重扫",
                checked = appPrefs.localLosslessOnly,
                onChange = { value -> AppPrefs.update { it.copy(localLosslessOnly = value) } },
            ),
            SettingRow.Title(
                id = "local.songs.title",
                text = tr("本地歌曲（${visible.size} 首）", "Local songs (${visible.size})"),
            ),
            SettingRow.Custom(id = "local.message.custom") {
                state.message?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = LocalYieYuTokens.current.accent,
                        modifier = Modifier.clickable { viewModel.consumeMessage() },
                    )
                }
            },
            SettingRow.Note(
                id = "local.empty.note",
                text = "过滤后没有歌曲（共 ${state.songs.size} 首），放宽上面的过滤试试。",
                altText = "还没有本地歌曲：选目录扫描，或打开单个音频文件。",
                useAlt = state.songs.isEmpty(),
                visible = visible.isEmpty(),
            ),
            SettingRow.Custom(id = "local.songs.custom") {
                visible.forEachIndexed { index, song ->
                    LocalSongRow(
                        song = song,
                        onPlay = { viewModel.playAt(visible, index) },
                        onRemove = { viewModel.remove(song) },
                    )
                }
            },
            SettingRow.Actions(
                id = "local.file.actions",
                actions = listOf(
                    SettingAction(
                        label = "打开单个音频文件",
                        onClick = {
                            launchFilePicker(
                                onMissingPicker = {
                                    Toast.makeText(
                                        context,
                                        "这台设备没有可用的文件选择器",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                },
                            ) {
                                // DSD 常被标成 octet-stream，一并放行（选错文件会如实报错）
                                filePicker.launch(
                                    arrayOf("audio/*", "application/octet-stream"),
                                )
                            }
                        },
                    ),
                    SettingAction(
                        label = "清空列表",
                        onClick = viewModel::clearList,
                        visible = state.songs.isNotEmpty(),
                    ),
                ),
            ),
            SettingRow.Note(
                id = "local.note",
                text = "在文件管理器里点音频文件也可以用本 App 打开播放（只读那一个文件）。" +
                    "移除/清空只动列表，不删文件本身。已下载的歌曲在下载页管理。",
            ),
            SettingRow.Custom(id = "local.duplicate.custom") {
                DuplicateSongsSection(
                    localSongs = state.songs,
                    onRemoveLocal = viewModel::remove,
                )
            },
            SettingRow.Actions(
                id = "local.nav.actions",
                actions = listOf(
                    SettingAction(
                        label = "下载设置",
                        onClick = { onNavigate(SettingsPage.DOWNLOAD) },
                    ),
                    SettingAction(
                        label = "缓存设置",
                        onClick = { onNavigate(SettingsPage.CACHE) },
                    ),
                ),
            ),
        ),
    )
}

/** 本地歌曲一行：点按播放，右侧移除（只动列表，不删文件） */
@Composable
private fun LocalSongRow(
    song: LocalSong,
    onPlay: () -> Unit,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .clickable(onClick = onPlay)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                song.title,
                style = MaterialTheme.typography.bodyMedium,
                color = LocalYieYuTokens.current.onBackground,
            )
        }
        TextButton(onClick = onRemove) { Text("移除") }
    }
}

/** 歌手 · 专辑 · 时长，缺项不占位 */
private fun localSongSubtitle(song: LocalSong): String = listOfNotNull(
    song.artist,
    song.album,
    song.durationMs.takeIf { it > 0 }?.let { durationMs ->
        val sec = durationMs / 1000
        "%d:%02d".format(sec / 60, sec % 60)
    },
).joinToString(" · ")

@Composable
private fun DownloadPage(state: SettingsUiState, viewModel: SettingsViewModel) {
    val context = LocalContext.current
    val dirPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val taken = runCatching {
            context.contentResolver.takePersistableUriPermission(uri, flags)
        }.isSuccess
        taken.takeUnless { it }?.let { _ ->
            Toast.makeText(
                context,
                "系统没有授予长期写入权限，重启 App 后可能需要重选目录",
                Toast.LENGTH_LONG,
            ).show()
        }
        viewModel.onDownloadDir(
            uri.toString(),
            uri.lastPathSegment?.substringAfterLast(':') ?: "已选择目录",
        )
    }

    SettingRows(
        listOf(
            SettingRow.Title(id = "download.path.title", text = "下载路径"),
            SettingRow.Info(
                id = "download.dir.info",
                label = "当前下载目录",
                value = state.downloadDirLabel ?: "还没有选择下载目录",
            ),
            SettingRow.Note(
                id = "download.dir.note",
                text = "走系统目录选择器授权，不需要存储权限；下载页选的也是同一个目录。",
            ),
            SettingRow.Actions(
                id = "download.dir.actions",
                actions = listOf(
                    SettingAction(
                        label = "更换目录",
                        altLabel = "选择下载目录",
                        useAlt = state.downloadDirLabel == null,
                        onClick = {
                            launchFilePicker(
                                onMissingPicker = {
                                    Toast.makeText(
                                        context,
                                        "这台设备没有可用的目录选择器",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                },
                            ) { dirPicker.launch(null) }
                        },
                        style = SettingActionStyle.BUTTON,
                    ),
                    SettingAction(
                        label = "清除",
                        onClick = { viewModel.onDownloadDir(null, null) },
                        visible = state.downloadDirLabel != null,
                    ),
                ),
            ),
            SettingRow.Title(id = "download.quality.title", text = "下载音质"),
            SettingRow.Note(
                id = "download.quality.note",
                text = "与播放音质完全独立：播放切档不影响下载，下载设高档也不费播放流量。" +
                    "这里是默认音质，也是歌曲三点菜单里「上次选择」的那一份——" +
                    "在菜单里选了哪档，这里就变成哪档；「下载全部」按这里的档位入队。" +
                    "只影响之后入队的下载；服务端实际给的档位会在下载列表如实显示",
            ),
            SettingRow.Segmented(
                id = "download.quality.segmented",
                options = AudioQuality.entries.map { it.label },
                selectedIndex = AudioQuality.entries.indexOf(state.downloadQuality),
                onSelect = { viewModel.onDownloadQuality(AudioQuality.entries[it]) },
            ),
            SettingRow.Message(
                id = "download.quality.message",
                state = state,
                anchor = SettingsMessageAnchor.DOWNLOAD,
            ),
            SettingRow.Title(id = "download.rules.title", text = "文件命名与下载规则"),
            SettingRow.Note(
                id = "download.rules.note",
                text = "命名模板只影响之后开始的下载，已下载/已命名的文件不改名（断点续传要对上原文件）。" +
                    "文件名末尾恒带 [平台-id 音质] 唯一后缀，防同名不同歌、同一首不同音质互相覆盖。",
            ),
            SettingRow.Segmented(
                id = "download.name.segmented",
                options = DownloadNameTemplate.entries.map { it.label },
                selectedIndex = DownloadNameTemplate.entries
                    .indexOf(state.downloadRules.nameTemplate),
                onSelect = {
                    viewModel.onDownloadRules(
                        state.downloadRules.copy(
                            nameTemplate = DownloadNameTemplate.entries[it],
                        ),
                    )
                },
            ),
            SettingRow.Note(
                id = "download.concurrent.note",
                text = "同时下载几首：弱网建议 1 首，多开会互相抢带宽。调大后排队任务立即开跑。",
            ),
            SettingRow.Segmented(
                id = "download.concurrent.segmented",
                options = listOf("1 首", "2 首", "3 首"),
                selectedIndex = state.downloadRules.maxConcurrent - 1,
                onSelect = {
                    viewModel.onDownloadRules(
                        state.downloadRules.copy(maxConcurrent = it + 1),
                    )
                },
            ),
            SettingRow.Toggle(
                id = "download.wifi.toggle",
                title = "仅 WiFi / 有线下载",
                hint = "在移动网络下排队等待，WiFi 回来自动开始；在任务开始时判定，" +
                    "已经开始下载的不会中途掐断。暂停、继续、重试仍在下载页操作",
                checked = state.downloadRules.wifiOnly,
                onChange = {
                    viewModel.onDownloadRules(state.downloadRules.copy(wifiOnly = it))
                },
            ),
        ),
    )
}

@Composable
private fun CachePage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onClearCacheRequest: () -> Unit,
    onDeleteDownloadsRequest: () -> Unit,
    externalPages: SettingsExternalPages = SettingsExternalPages(),
) {
    val usage = state.cacheUsage
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    val limitOptions = listOf(0, 100, 300, 500, 1024)
    SettingRows(
        listOf(
            // 占用还没统计出来时整段不渲染，不留一个孤标题
            SettingRow.Title(
                id = "cache.usage.title",
                text = "缓存占用",
                visible = usage != null,
            ),
            SettingRow.Custom(id = "cache.usage.custom", visible = usage != null) {
                usage?.let { current ->
                    SettingRows(
                        listOf(
                            SettingRow.Info(
                                id = "cache.playback.info",
                                label = "播放缓存",
                                value = "${formatSettingsBytes(current.playbackBytes)}" +
                                    "（流式播放无磁盘缓存）",
                            ),
                            SettingRow.Custom(id = "cache.urlcache.custom") {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            "播放链接缓存",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = LocalYieYuTokens.current.onBackground,
                                        )
                                        SettingsNote(
                                            "内存中现有 ${state.cachedUrls} 条" +
                                                "（直链寿命按分钟算，超时自动重新解析）",
                                        )
                                    }
                                    TextButton(onClick = viewModel::clearUrlCache) {
                                        Text("清空")
                                    }
                                }
                            },
                            SettingRow.Message(
                                id = "cache.urlcache.message",
                                state = state,
                                anchor = SettingsMessageAnchor.URL_CACHE,
                            ),
                            SettingRow.Info(
                                id = "cache.smart.info",
                                label = "智能离线缓存",
                                value = "${formatSettingsBytes(current.smartBytes)}" +
                                    "（在下载页「智能缓存」板块管理）",
                            ),
                            SettingRow.Info(
                                id = "cache.cover.info",
                                label = "封面缓存",
                                value = formatSettingsBytes(current.coverBytes),
                            ),
                            SettingRow.Info(
                                id = "cache.download.info",
                                label = "下载文件",
                                value = "${formatSettingsBytes(current.downloadBytes)} · " +
                                    "${current.downloadFileCount} 个文件",
                            ),
                            SettingRow.Info(
                                id = "cache.other.info",
                                label = "其他缓存",
                                value = formatSettingsBytes(current.otherBytes),
                            ),
                            SettingRow.Info(
                                id = "cache.total.info",
                                label = "可清理缓存合计",
                                value = formatSettingsBytes(current.totalCacheBytes),
                            ),
                            SettingRow.Note(
                                id = "cache.active.note",
                                text = "${current.activeDownloadCount} 个下载排队/进行中/暂停中，" +
                                    "清理不会碰它们的文件",
                                visible = current.activeDownloadCount > 0,
                            ),
                        ),
                    )
                }
            },
            SettingRow.Title(id = "cache.clean.title", text = "缓存清理"),
            SettingRow.Actions(
                id = "cache.clean.actions",
                actions = listOf(
                    SettingAction(
                        label = "清理缓存",
                        onClick = onClearCacheRequest,
                        enabled = !state.clearingCache,
                        busy = state.clearingCache,
                        busyLabel = "清理中…",
                        style = SettingActionStyle.BUTTON,
                        tertiary = true,
                    ),
                    SettingAction(
                        label = "删除已完成下载",
                        onClick = onDeleteDownloadsRequest,
                        enabled = !state.deletingDownloads &&
                            (state.cacheUsage?.finishedDownloadCount ?: 0) > 0,
                        busy = state.deletingDownloads,
                        busyLabel = "删除中…",
                    ),
                ),
            ),
            SettingRow.Note(
                id = "cache.clean.note",
                text = "清理缓存 = 链接缓存 + 封面/图片缓存 + 其他缓存 + 搜索历史，" +
                    "不删下载文件；删下载文件单独确认，只删已完成的",
            ),
            SettingRow.Message(
                id = "cache.clean.message",
                state = state,
                anchor = SettingsMessageAnchor.CACHE,
            ),
            SettingRow.Title(id = "cache.limit.title", text = "缓存上限"),
            SettingRow.Segmented(
                id = "cache.limit.segmented",
                options = listOf("不限", "100MB", "300MB", "500MB", "1GB"),
                selectedIndex = limitOptions.indexOf(appPrefs.cacheLimitMb)
                    .coerceAtLeast(0),
                onSelect = { index -> viewModel.onCacheLimitMb(limitOptions[index]) },
            ),
            SettingRow.Note(
                id = "cache.limit.note",
                text = "上限只管可清理缓存（封面/图片/其他），不含下载文件。" +
                    "改完立即执行淘汰，之后每次启动也会自动执行一次：" +
                    "先删最旧的其他缓存，还超就整清图片/封面缓存（保留当前曲封面）。" +
                    "播放是流式无磁盘缓存，不占这份上限。",
            ),
            SettingRow.Info(
                id = "cache.limit.info",
                label = "当前 / 上限",
                value = "${formatSettingsBytes(usage?.totalCacheBytes ?: 0L)} / " +
                    "${appPrefs.cacheLimitMb}MB",
                visible = appPrefs.cacheLimitMb > 0 && usage != null,
            ),
            // 字体/视频壁纸/主题残留/崩溃日志的占用与清理（filesDir，与缓存分开管）
            SettingRow.Custom(id = "cache.storage.custom") { StorageCleanupSection() },
            SettingRow.Title(id = "cache.web.title", text = "网页数据"),
            SettingRow.Note(
                id = "cache.web.note",
                text = "网页数据：平台登录的 Cookie 加密存在本机，清缓存不会清登录态；" +
                    "要清某个平台的登录数据，在「平台账号登录」里退出登录即彻底删除。",
            ),
        ),
    )
}

@Composable
private fun BackupSettingsPage(viewModel: SettingsViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tokens = LocalYieYuTokens.current
    var preview by remember { mutableStateOf<BackupPreview?>(null) }
    var strategy by rememberSaveable { mutableStateOf(BackupImportStrategy.MERGE.name) }
    var busy by remember { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val text = viewModel.exportBackupText()
                    context.contentResolver.openOutputStream(uri, "wt")?.use { output ->
                        output.write(text.toByteArray(Charsets.UTF_8))
                    } ?: error("打不开这个文件")
                }
            }
            busy = false
            message = "备份已导出".takeIf { result.isSuccess }
                ?: settingsErrorMessage(
                    "备份没导出成功：换个位置或检查存储空间再试",
                    result.exceptionOrNull(),
                )
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        input.readBytesCapped(
                            BackupRepository.MAX_BACKUP_BYTES,
                            BackupRepository.MSG_FILE_TOO_LARGE,
                        )
                    } ?: error("打不开这个文件")
                    viewModel.previewBackup(bytes.toString(Charsets.UTF_8)).getOrThrow()
                }
            }
            busy = false
            result.onSuccess { preview = it }
                .onFailure {
                    message = settingsErrorMessage(
                        "这个文件读不了或不是备份文件，换一个备份文件再试",
                        it,
                    )
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }
        }
    }

    SettingRows(
        listOf(
            SettingRow.Title(id = "backup.export.title", text = "导出"),
            SettingRow.Note(
                id = "backup.export.note",
                text = "把收藏、歌单、最近播放、播放/音效设置与预设（含头追踪/个人HRTF/动态范围扩展/房间EQ与档案/IR来源）、" +
                    "主题与字体选择、问候昵称、界面与桌面歌词（含版式/对齐/第二行）、" +
                    "番茄专注设置与记录、流量历史聚合、敲击切歌与空间声场、智能缓存/音乐闹钟/歌词校准设置导出为单个文件；" +
                    "导入的 IR 文件会内嵌（单个≤4MB、总量≤8MB，超限的跳过并在导入预览里明示）；" +
                    "文件带格式版本与校验和，损坏会被拒绝。与资料库页的备份是同一份数据。",
            ),
            SettingRow.Note(
                id = "backup.exclude.note",
                text = "不会导出：夜雨解析地址与密钥、卡密、cookie/登录态、背景图/视频壁纸/字体文件、" +
                    "下载任务与目录授权、播放队列、听歌统计、智能缓存与录音文件本体。",
            ),
            SettingRow.Action(
                id = "backup.export.action",
                action = SettingAction(
                    label = "导出备份文件",
                    onClick = {
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.CHINA)
                            .format(Date())
                        launchFilePicker(
                            onMissingPicker = {
                                message = "这台设备没有可用的文件选择器，无法导出"
                            },
                        ) { exportLauncher.launch("yieyu-backup-$stamp.json") }
                    },
                    enabled = !busy,
                    style = SettingActionStyle.BUTTON,
                    fullWidth = true,
                ),
            ),
            SettingRow.Title(id = "backup.restore.title", text = "恢复"),
            SettingRow.Note(
                id = "backup.restore.note",
                text = "导入时先预览内容，再选合并还是覆盖。",
            ),
            SettingRow.Action(
                id = "backup.import.action",
                action = SettingAction(
                    label = "从备份文件导入",
                    onClick = {
                        launchFilePicker(
                            onMissingPicker = {
                                message = "这台设备没有可用的文件选择器，无法导入"
                            },
                        ) { importLauncher.launch(arrayOf("*/*")) }
                    },
                    enabled = !busy,
                    style = SettingActionStyle.OUTLINED,
                    fullWidth = true,
                ),
            ),
            SettingRow.Busy(
                id = "backup.busy",
                text = "处理中…",
                visible = busy,
            ),
            SettingRow.Custom(id = "backup.message.custom") {
                message?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = tokens.accent)
                }
            },
            SettingRow.Custom(id = "backup.preview.custom") {
                preview?.let { currentPreview ->
                    BackupPreviewDialog(
                        preview = currentPreview,
                        strategyName = strategy,
                        onStrategyChange = { strategy = it },
                        onDismiss = {
                            preview = null
                            viewModel.discardBackup()
                        },
                        onConfirm = { chosen ->
                            preview = null
                            viewModel.applyBackup(chosen)
                                .onSuccess {
                                    message = "已合并导入备份".takeIf {
                                        chosen == BackupImportStrategy.MERGE
                                    } ?: "已覆盖恢复备份"
                                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                                }
                                .onFailure {
                                    message = settingsErrorMessage(
                                        "备份没恢复成功：本机数据没动，重新导入再试",
                                        it,
                                    )
                                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                                }
                        },
                    )
                }
            },
        ),
    )
}

/** 备份导入预览：内容清单 + 合并/覆盖策略选择，确认副作用由调用处处理 */
@Composable
private fun BackupPreviewDialog(
    preview: BackupPreview,
    strategyName: String,
    onStrategyChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (BackupImportStrategy) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导入备份？") },
        text = {
            Column {
                Text(
                    backupPreviewText(preview),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(12.dp))
                BackupStrategyRow(
                    selected = strategyName == BackupImportStrategy.MERGE.name,
                    title = "合并（推荐）",
                    subtitle = "收藏/歌单/最近取并集，同名歌单合并曲目；本机设置与主题不变",
                    onClick = { onStrategyChange(BackupImportStrategy.MERGE.name) },
                )
                BackupStrategyRow(
                    selected = strategyName == BackupImportStrategy.OVERWRITE.name,
                    title = "覆盖",
                    subtitle = "资料库整体替换为备份内容，设置/主题/预设/字体选择也一并恢复（背景图与视频壁纸保留本机的）",
                    onClick = { onStrategyChange(BackupImportStrategy.OVERWRITE.name) },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val chosen = BackupImportStrategy.entries
                    .firstOrNull { it.name == strategyName } ?: BackupImportStrategy.MERGE
                onConfirm(chosen)
            }) { Text("确认导入") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/** 备份预览清单文案：固定行 + 条件行声明式清单（顺序即展示顺序）。尾换行与旧 buildString 一致：
 * 每行 appendLine 结尾，唯视频壁纸行是 append 无尾换行。 */
private fun backupPreviewText(preview: BackupPreview): String {
    fun has(label: String, present: Boolean): String =
        "$label ${"有".takeIf { present } ?: "无"}"
    val lines = buildList {
        add(
            "导出于 " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
                .format(Date(preview.exportedAtMs)),
        )
        add("收藏 ${preview.favoriteCount} 首")
        add("歌单 ${preview.playlistCount} 个（共 ${preview.playlistSongCount} 首）")
        add("最近播放 ${preview.recentCount} 条")
        add("均衡预设 ${preview.eqPresetCount} 组")
        add("搜索历史 ${preview.searchHistoryCount} 条")
        add(
            "${has("主题参数", preview.hasTheme)} · " +
                "${has("播放设置", preview.hasPlaybackSettings)} · " +
                has("界面/桌面歌词设置", preview.hasExtraSettings),
        )
        preview.desktopLyricStyleLabel?.let { label ->
            add("桌面歌词版式 $label（含对齐/第二行设置）")
        }
        addAll(
            listOf(
                (preview.focusRecordCount > 0) to
                    "番茄专注记录 ${preview.focusRecordCount} 条（含专注设置）",
                preview.hasDataUsageHistory to
                    "流量历史聚合 有（覆盖恢复时整体替换）",
                preview.hasSensorSettings to "敲击切歌/空间声场设置 有",
                preview.hasAdvancedAudioSettings to
                    "高级音效（头追踪/个人HRTF/动态范围扩展/房间EQ/IR来源） 有",
                (!preview.hasAdvancedAudioSettings && preview.hasPlaybackSettings) to
                    "高级音效 备份里没有（旧备份），覆盖恢复保留本机这组设置",
                (preview.roomProfileCount > 0) to
                    "房间声学档案 ${preview.roomProfileCount} 个",
                (preview.importedIrCount > 0) to
                    "导入 IR 文件 ${preview.importedIrCount} 个（已内嵌，恢复按原样写回）",
                (preview.importedIrSkippedCount > 0) to
                    "另有 ${preview.importedIrSkippedCount} 个导入 IR 超过备份上限，未随备份走",
                preview.hasSmartAlarmSettings to
                    "智能缓存/音乐闹钟/歌词校准/录音格式设置 有",
                (preview.downloadedFontCount > 0) to
                    "已下载字体记录 ${preview.downloadedFontCount} 款" +
                    "（文件不随备份走，恢复后需重新下载）",
                preview.hasVideoWallpaper to
                    "备份时用了视频壁纸（文件不随备份走，恢复保留本机壁纸）",
            ).filter { (present, _) -> present }.map { (_, line) -> line },
        )
    }
    return lines.joinToString(
        "\n",
        postfix = "".takeIf { preview.hasVideoWallpaper } ?: "\n",
    )
}

@Composable
private fun BackupStrategyRow(
    selected: Boolean,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().highlightClickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CapsuleRadio(selected = selected)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.labelSmall)
        }
    }
}

// ---------------------------------------------------------------- 工具与应用

@Composable
private fun AdvancedPage(
    state: SettingsUiState,
    onNavigate: (SettingsPage) -> Unit,
) {
    SettingRows(
        listOf(
            SettingRow.Title(id = "advanced.network.title", text = "网络"),
            SettingRow.Info(
                id = "advanced.network.info",
                label = "当前网络",
                value = "非计费网络（WiFi 等）",
                altValue = "计费网络",
                useAlt = state.meteredNetwork,
            ),
            SettingRow.Note(
                id = "advanced.network.note",
                text = "省流量封顶在播放设置；明文 http 放行在第三方解析服务（ALLOW_HTTP）。",
            ),
            SettingRow.Actions(
                id = "advanced.nav.actions",
                actions = listOf(
                    SettingAction(
                        label = "播放设置",
                        onClick = { onNavigate(SettingsPage.PLAYBACK) },
                    ),
                    SettingAction(
                        label = "解析服务",
                        onClick = { onNavigate(SettingsPage.RESOLVER) },
                    ),
                ),
            ),
            SettingRow.Title(id = "advanced.picker.title", text = "文件选择器"),
            SettingRow.Note(
                id = "advanced.picker.note",
                text = "背景图、下载目录、备份文件都走系统文件/相册选择器授权，" +
                    "不需要存储权限；相册选图不可用的机型会自动降级为文件选图。",
            ),
        ),
    )
}

/** 版本更新检查：先问自有中继、回退 GitHub 滚动 CI 包，按 CI 编号比新旧。
 * 有新版软件内下载（进度可见、包名签名校验后弹系统安装），不跳浏览器；
 * 无新版/比不出/失败如实文案。 */
@Composable
fun UpdateCheckSection(currentVersionName: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<UpdateCheckResult?>(null) }
    var downloading by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }
    var downloadNote by remember { mutableStateOf<String?>(null) }
    var readyFile by remember { mutableStateOf<java.io.File?>(null) }

    SettingRows(
        listOf(
            SettingRow.Actions(
                id = "update.actions",
                centered = true,
                actions = listOf(
                    SettingAction(
                        label = tr("检查更新", "Check for updates"),
                        onClick = {
                            checking = true
                            result = null
                            scope.launch {
                                result = UpdateChecker.check(currentVersionName)
                                checking = false
                            }
                        },
                        enabled = !checking,
                        busy = checking,
                        busyLabel = "检查中…",
                        style = SettingActionStyle.BUTTON,
                    ),
                    SettingAction(
                        label = "发布页",
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Intent.ACTION_VIEW,
                                        Uri.parse(UpdateChecker.RELEASES_PAGE),
                                    ),
                                )
                            }
                        },
                    ),
                ),
            ),
        ),
    )
    when (val r = result) {
        is UpdateCheckResult.NewVersion -> {
            Text(
                when {
                    r.comparisonUnknown ->
                        "查到 CI 包" +
                            (r.remoteRun?.let { " #$it" } ?: "") +
                            (r.commit?.let { "（$it）" } ?: "") +
                            "，但比不出和本机新旧，自己核对再装"
                    r.remoteRun != null ->
                        "有新包 CI #${r.remoteRun}（当前 #${r.currentRun}" +
                            (r.commit?.let { "，$it" } ?: "") + "）"
                    else -> "有新版本 ${r.tag}（当前 $currentVersionName）"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = LocalYieYuTokens.current.accent,
            )
            Button(
                enabled = !downloading,
                onClick = {
                    when (val file = readyFile) {
                        null -> scope.launch {
                            downloading = true
                            progress = 0f
                            downloadNote = null
                            when (val url = r.downloadUrl) {
                                null -> downloadNote =
                                    "没找到适合本机架构的直链，去发布页自己核对架构再装"
                                else -> when (
                                    val outcome = UpdateDownloader.download(
                                        context, url, r.assetName, r.sha256,
                                    ) { downloaded, total ->
                                        progress = when {
                                            total > 0 ->
                                                downloaded.toFloat() / total
                                            else -> 0f
                                        }
                                    }
                                ) {
                                    is UpdateDownloadResult.Ready -> {
                                        readyFile = outcome.file
                                        downloadNote = "下载完成，校验通过"
                                        UpdateDownloader.install(
                                            context, outcome.file,
                                        )?.let { downloadNote = it }
                                    }
                                    is UpdateDownloadResult.Failed ->
                                        downloadNote = outcome.reason
                                }
                            }
                            downloading = false
                        }
                        else -> UpdateDownloader.install(context, file)
                            ?.let { downloadNote = it }
                    }
                },
            ) {
                Text(
                    when {
                        downloading ->
                            "下载中 ${(progress * 100).toInt()}%"
                        readyFile != null -> "安装新版"
                        r.assetName == null -> "软件内下载"
                        else -> "软件内下载适合本机架构的包"
                    },
                )
            }
            when {
                downloading -> LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                )
                else -> Unit
            }
            SettingsNote(
                downloadNote ?: when (val assetName = r.assetName) {
                    null -> "已按本机架构选包，软件内下载后校验包名与签名再弹安装。"
                    else -> "已按本机架构选好 $assetName，软件内下载后校验包名与签名再弹安装。"
                },
            )
        }
        is UpdateCheckResult.UpToDate -> SettingsNote(
            when (val remoteRun = r.remoteRun) {
                null -> "已是最新版本（GitHub 最新 ${r.latestTag}，当前 $currentVersionName）。"
                else -> "已是最新 CI 包 #$remoteRun（当前 #${r.currentRun}" +
                    (r.commit?.let { "，$it" } ?: "") + "）。"
            },
        )
        is UpdateCheckResult.Failed -> SettingsNote(r.reason)
        null -> Unit
    }
}

@Composable
private fun AboutPage(state: SettingsUiState, onNavigate: (SettingsPage) -> Unit) {
    // 结构与弹层在 AboutSettingsPage.kt（MPDL 结构），此处只挂载
    AboutSettingsPage(state, onNavigate)
}
