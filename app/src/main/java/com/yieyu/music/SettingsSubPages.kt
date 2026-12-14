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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import com.yieyu.core.ui.CapsuleSegmented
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

/**
 * 设置子页内容：每个子页只放该主题的项，项多时子页内再按小节分组
 * （如播放设置 → 音质与顺序 / 播放行为 / 声音打断 / 音效 / 省流量），
 * 不把所有开关堆成一个长页。透明底，文字走主题令牌。
 * 没有的功能如实标注「未接入」+ 原因，不做假开关。
 */
@Composable
internal fun SettingsPageContent(
    page: SettingsPage,
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onNavigate: (SettingsPage) -> Unit,
    onClearCacheRequest: () -> Unit,
    onDeleteDownloadsRequest: () -> Unit,
) {
    when (page) {
        SettingsPage.GENERAL -> GeneralPage(state, onNavigate)
        SettingsPage.THEME -> ThemePage()
        SettingsPage.INTERFACE -> InterfacePage(onNavigate)
        SettingsPage.PLAYBACK -> PlaybackPage(state, viewModel)
        SettingsPage.USB_DAC_DSD -> UsbDacDsdPage()
        SettingsPage.PLAYER -> PlayerPage()
        SettingsPage.LYRIC_APP -> LyricAppPage(onNavigate)
        SettingsPage.DESKTOP_LYRIC -> DesktopLyricSettingsSection()
        SettingsPage.NOTIFICATION -> NotificationPage(state, viewModel, onNavigate)
        SettingsPage.PRACTICE_HEARING -> PracticeHearingPage()
        SettingsPage.ROOM_IR -> RoomIrPage()
        SettingsPage.GESTURE_SKIP -> GestureSkipPage()
        SettingsPage.FOCUS_STATS -> FocusAndStatsPage()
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

/**
 * 启动系统文件/目录选择器：设备上没有可用选择器时走 [onMissingPicker]
 * 如实报错（各页文案不同），不让 ActivityNotFoundException 崩页面。
 */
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
    SettingsSectionTitle(tr("语言", "Language"))
    CapsuleSegmented(
        options = AppLanguage.entries.map { it.label },
        selectedIndex = appPrefs.language.ordinal,
        onSelect = { index ->
            AppPrefs.update { it.copy(language = AppLanguage.entries[index]) }
        },
    )
    SettingsNote(
        tr(
            "切换即时生效，不用重启。已翻译：底栏、设置列表与主要子页、" +
                "搜索与歌单主流程；未翻译处回退中文，不会空白。",
            "Applies instantly, no restart needed. Translated: bottom bar, " +
                "settings list and main subpages, search and library flows; " +
                "untranslated text falls back to Chinese.",
        ),
    )

    SettingsSectionTitle("反馈")
    SettingsToggleRow(
        title = "震动反馈",
        hint = "点按、切换等操作时的触感反馈；关掉后全 App 不再震动",
        checked = hapticsEnabled,
        onChange = { value ->
            hapticsEnabled = value
            prefs.edit().putBoolean("haptics_enabled", value).apply()
        },
    )

    SettingsSectionTitle("歌曲列表与搜索习惯")
    SettingsInfoRow("当前音源平台", state.platform)
    SettingsNote("当前平台「${state.platform}」：${state.platformNote}")
    SettingsNote("搜索平台在搜索页切换；搜索历史随「缓存设置 → 清理缓存」一并清除。")
    TextButton(onClick = { onNavigate(SettingsPage.CACHE) }) { Text("去缓存设置") }
}

@Composable
private fun ThemePage() {
    SettingsSectionTitle("背景图与自定义颜色")
    AppearanceSettingsSection(part = AppearancePart.THEME)

    SettingsSectionTitle("主题模式")
    SettingsNote(
        "只有一套完全自定义的主题（按你的要求）：不跟随系统、没有预设主题。" +
            "深浅靠上面的文字深浅与遮罩调节；动态取色在上方强调色处选来源" +
            "（手动 / 随背景图 / 随当前封面）。",
    )
}

@Composable
private fun InterfacePage(onNavigate: (SettingsPage) -> Unit) {
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()

    SettingsSectionTitle(tr("首页问候", "Home greeting"))
    HomeGreetingSettingsSection()

    SettingsSectionTitle(tr("字体", "Font"))
    FontSettingsSection()

    SettingsSectionTitle(tr("底栏样式", "Bottom bar"))
    CapsuleSegmented(
        options = BottomBarStyle.entries.map { it.label },
        selectedIndex = appPrefs.bottomBarStyle.ordinal,
        onSelect = { index ->
            AppPrefs.update { it.copy(bottomBarStyle = BottomBarStyle.entries[index]) }
        },
    )
    SettingsToggleRow(
        title = tr("底栏文字标签", "Bottom bar labels"),
        hint = tr("关掉只剩图标，底栏更矮", "Icons only when off"),
        checked = appPrefs.bottomBarLabels,
        onChange = { value -> AppPrefs.update { it.copy(bottomBarLabels = value) } },
    )
    SettingsToggleRow(
        title = tr("迷你播放器", "Mini player"),
        hint = "有播放队列时悬浮在底栏上方，点按进播放页；关掉后从通知栏进播放页",
        checked = appPrefs.miniPlayerEnabled,
        onChange = { value -> AppPrefs.update { it.copy(miniPlayerEnabled = value) } },
    )

    SettingsSectionTitle(tr("返回与手势", "Back & gestures"))
    SettingsToggleRow(
        title = "设置子页返回先回列表",
        hint = "开：在设置子页按返回先回设置列表；关：直接退出设置页。" +
            "系统返回手势/按键本身由系统决定，这里只管 App 内的返回层级",
        checked = appPrefs.settingsBackToList,
        onChange = { value -> AppPrefs.update { it.copy(settingsBackToList = value) } },
    )
    SettingsToggleRow(
        title = "重按当前 Tab 回根页面",
        hint = "在二级页重按底部当前 Tab，弹回该 Tab 的根页面",
        checked = appPrefs.retapTabToRoot,
        onChange = { value -> AppPrefs.update { it.copy(retapTabToRoot = value) } },
    )
    SettingsNote(
        "播放页横滑切歌已按你的要求移除（与左右浏览歌词冲突），" +
            "不提供开关；迷你播放器横滑切歌、队列左滑删除保持原样。",
    )
    SettingsNote(
        "摇一摇切歌、前置摄像头隔空挥手切歌在单独一页，两个开关默认关；" +
            "摄像头权限只在你打开隔空挥手开关时才申请。",
    )
    TextButton(onClick = { onNavigate(SettingsPage.GESTURE_SKIP) }) {
        Text("去摇一摇与手势切歌")
    }

    SettingsSectionTitle(tr("外观", "Appearance"))
    SettingsNote("布局固定一套；外观差异靠主题与背景（背景图、玻璃、强调色、深浅文字）调节。")
    TextButton(onClick = { onNavigate(SettingsPage.THEME) }) { Text("去主题与背景调节") }
}

// ---------------------------------------------------------------- 播放与歌词

@Composable
private fun PlaybackPage(state: SettingsUiState, viewModel: SettingsViewModel) {
    val tokens = LocalYieYuTokens.current
    SettingsNote("改完立刻生效，不用点应用")

    SettingsSectionTitle("音质与顺序")
    Text("播放音质", style = MaterialTheme.typography.bodyMedium, color = tokens.onBackground)
    SettingsNote("与下载音质独立；切换后当前曲按新档位重新取链，服务端实际档位以播放页显示为准")
    CapsuleSegmented(
        options = AudioQuality.entries.map { it.label },
        selectedIndex = AudioQuality.entries.indexOf(state.playbackQuality),
        onSelect = { viewModel.onPlaybackQuality(AudioQuality.entries[it]) },
    )
    Text("播放顺序", style = MaterialTheme.typography.bodyMedium, color = tokens.onBackground)
    CapsuleSegmented(
        options = listOf("列表循环", "单曲循环", "随机播放"),
        selectedIndex = state.playMode.ordinal,
        onSelect = { viewModel.onPlayMode(PlayMode.entries[it]) },
    )

    SettingsSectionTitle("播放行为")
    SettingsToggleRow(
        title = "播放失败自动跳过",
        hint = "彻底取不到链的歌自动跳下一首（单曲循环 / 队列只有一首时不跳）",
        checked = state.autoSkipOnError,
        onChange = viewModel::onAutoSkipOnError,
    )
    SettingsToggleRow(
        title = "启动后自动播放",
        hint = "冷启动接着播上次那首（默认只恢复队列，不自动出声）",
        checked = state.autoPlayOnStart,
        onChange = viewModel::onAutoPlayOnStart,
    )
    SettingsToggleRow(
        title = "无缝播放",
        hint = "提前解析下一首直链并预缓冲，切歌不停顿（倍速/变调/淡化在播放页调音面板）",
        checked = state.gaplessEnabled,
        onChange = viewModel::onGaplessEnabled,
    )

    SettingsSectionTitle("声音打断")
    Text("其他应用出声时", style = MaterialTheme.typography.bodyMedium, color = tokens.onBackground)
    SettingsNote(
        "暂停播放：来电/导航等临时打断先暂停、结束自动续播，别的播放器开播则暂停不抢回。" +
            "压低音量：导航提示这类只把音量压低继续播，来电仍暂停。" +
            "共同播放：不抢音频焦点，和别的 App 一起响。",
    )
    CapsuleSegmented(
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
    )
    SettingsToggleRow(
        title = "耳机拔出时暂停",
        hint = "有线耳机拔出 / 蓝牙断开自动暂停，避免声音突然窜到外放；重新插上不自动出声",
        checked = state.pauseOnNoisy,
        onChange = viewModel::onPauseOnNoisy,
    )

    SettingsSectionTitle("音效（EQ / 混响 / 环绕）")
    SettingsNote(
        "EQ、混响、环绕、Vinyl、Hi-Res 在播放页调音面板调，参数已持久化，" +
            "重启 App 自动恢复（HRTF 除外，见下）。这里只显示当前状态，不重复放一套开关。",
    )
    SettingsInfoRow("当前音效", state.effectSummary)
    SettingsInfoRow("主增益", "${state.masterGainPercent}%")
    if (state.hrtfPendingRestore) {
        SettingsNote(
            "HRTF 上次关 App 时开着，重启后没有自动恢复" +
                "（传感器与耳机状态每次不同），需要的话在播放页调音面板手动打开",
        )
    }
    SettingsToggleRow(
        title = "响度均衡（EBU R128）",
        hint = "按 Integrated LUFS 慢速拉平音量，真峰值天花板防爆，静音段冻结",
        checked = state.loudnessEnabled,
        onChange = viewModel::onLoudnessEnabled,
    )
    // 档位恒显：开关关时置灰，不藏起来
    Text(
        "目标响度（LUFS）",
        style = MaterialTheme.typography.bodyMedium,
        color = tokens.onBackground,
    )
    CapsuleSegmented(
        enabled = state.loudnessEnabled,
        options = listOf("-20", "-18", "-16", "-14", "-12"),
        selectedIndex = listOf(-20f, -18f, -16f, -14f, -12f)
            .indexOfFirst { kotlin.math.abs(it - state.loudnessTargetDb) < 0.5f }
            .coerceAtLeast(0),
        onSelect = {
            viewModel.onLoudnessTarget(listOf(-20f, -18f, -16f, -14f, -12f)[it])
        },
    )
    SettingsToggleRow(
        title = "首尾静音裁剪",
        hint = "测到首部静音跳到内容起点（每曲只跳一次），尾部静音提前切歌；没测到不猜",
        checked = state.silenceTrimEnabled,
        onChange = viewModel::onSilenceTrimEnabled,
    )
    SettingsInlineMessage(state, SettingsMessageAnchor.EFFECTS)

    SettingsSectionTitle("省流量")
    SettingsToggleRow(
        title = "省流量模式",
        hint = "计费网络（移动数据/计费热点）上自动把播放音质封顶到下面档位，" +
            "回 WiFi 自动恢复你选的档位；不打断正在播的这首，下一首生效",
        checked = state.dataSaverEnabled,
        onChange = viewModel::onDataSaverEnabled,
    )
    Text("计费网络音质上限", style = MaterialTheme.typography.bodyMedium, color = tokens.onBackground)
    CapsuleSegmented(
        enabled = state.dataSaverEnabled,
        options = AudioQuality.entries.map { it.label },
        selectedIndex = AudioQuality.entries.indexOf(state.dataSaverQuality),
        onSelect = { viewModel.onDataSaverQuality(AudioQuality.entries[it]) },
    )
    SettingsInfoRow(
        "当前网络",
        when {
            state.dataSaverActive ->
                "计费网络 · 省流量封顶中（上限 ${state.dataSaverQuality.label}）"
            state.meteredNetwork -> "计费网络"
            else -> "非计费网络（WiFi 等）"
        },
    )
    SettingsInlineMessage(state, SettingsMessageAnchor.PLAYBACK)

    SettingsSectionTitle("DLNA 投屏")
    DlnaSettingsSection()

    SettingsSectionTitle("音乐闹钟")
    MusicAlarmSettingsSection()
}

@Composable
private fun PlayerPage() {
    SettingsSectionTitle("封面与频谱")
    AppearanceSettingsSection(part = AppearancePart.PLAYER)

    SettingsSectionTitle("歌曲信息、进度与迷你播放器")
    SettingsNote("播放页固定展示歌名、歌手、进度与歌词窗；封面形态与频谱样式在上方调。")
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    SettingsToggleRow(
        title = "迷你播放器",
        hint = "有播放队列时悬浮在底栏上方，点按进播放页（与界面设置里同一开关）",
        checked = appPrefs.miniPlayerEnabled,
        onChange = { value -> AppPrefs.update { it.copy(miniPlayerEnabled = value) } },
    )
    MiniPlayerLyricToggleRow()
}

@Composable
private fun LyricAppPage(onNavigate: (SettingsPage) -> Unit) {
    // 歌词显示大板块（内容与交互/字号与排版/当前行位置/歌词动效/
    // 歌词顺序与启用/时间偏移说明）自带小节标题，整段在
    // LyricAppearanceSettingsSection 内；校准与桌面歌词接在其下方
    LyricAppearanceSettingsSection()

    SettingsSectionTitle("歌词校准")
    LyricCalibrationSection()

    SettingsSectionTitle("桌面歌词")
    SettingsNote("桌面悬浮歌词的版式、字号、配色与锁定在「桌面歌词设置」里单独调。")
    TextButton(onClick = { onNavigate(SettingsPage.DESKTOP_LYRIC) }) {
        Text("去桌面歌词设置")
    }
}

@Composable
private fun NotificationPage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onNavigate: (SettingsPage) -> Unit,
) {
    SettingsSectionTitle("通知栏")
    SettingsNote(
        "通知栏提供播放控制与当前歌曲信息，样式随系统媒体通知走，未接入自定义操作按钮配置。",
    )
    NotificationHealthSection()

    SettingsSectionTitle("蓝牙 / 车载歌词推送")
    SettingsNote(
        "把当前歌词行写进蓝牙/车机会话信息。车机和耳机没有歌词栏，只能借标题/副标题栏；" +
            "到底显不显示、显示哪一栏取决于车机/耳机的协议与固件，" +
            "本机只能保证写进去且不刷爆蓝牙。通知栏不受影响，仍显示歌名与歌手",
    )
    CapsuleSegmented(
        options = CarLyricMode.entries.map { it.label },
        selectedIndex = CarLyricMode.entries.indexOf(state.carLyricMode),
        onSelect = { viewModel.onCarLyricMode(CarLyricMode.entries[it]) },
    )

    SettingsSectionTitle("系统联动（歌词推送）")
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    SettingsToggleRow(
        title = "Lyricon（词幕）歌词推送",
        hint = "按官方 Provider 协议推送整首歌词（行/逐字/翻译）+ 进度。" +
            "显示需要你装 Lyricon 并在 LSPosed 启用其模块（作用域：系统界面）；" +
            "没装时推送无副作用。需要 Android 8.1+",
        checked = appPrefs.lyriconEnabled,
        onChange = { value -> AppPrefs.update { it.copy(lyriconEnabled = value) } },
    )
    SettingsToggleRow(
        title = "音乐上岛（流体云 / 锁屏歌词）",
        hint = "把整首 LRC 按 lyricInfo 协议写进媒体会话，供 ColorOS 等系统" +
            "流体云/锁屏歌词读取。是否真的上岛取决于系统版本与白名单，" +
            "本机只能保证按协议写进去",
        checked = appPrefs.islandLyricEnabled,
        onChange = { value -> AppPrefs.update { it.copy(islandLyricEnabled = value) } },
    )
    TextButton(onClick = { onNavigate(SettingsPage.DESKTOP_LYRIC) }) {
        Text("桌面悬浮歌词去「桌面歌词设置」")
    }

    SettingsSectionTitle("锁屏歌词")
    SettingsNote(
        "Android 没有公开的锁屏歌词接口，任何 App 都不能直接往锁屏上画歌词。" +
            "系统允许范围内能做的是两条真实通道：一是把整首歌词按 lyricInfo " +
            "协议写进媒体会话（ColorOS 等系统的流体云/锁屏歌词会读）；" +
            "二是把当前歌词行借媒体会话的副标题栏，锁屏媒体卡片的副标题" +
            "就显示当前行。两条都写进去，但最终显不显示、多久刷新一次" +
            "由系统/ROM 决定，本机保证不了——这是边界，不是开关没接。",
    )
    SettingsInfoRow(
        "上岛通道（lyricInfo）",
        if (appPrefs.islandLyricEnabled) "已开启" else "未开启",
    )
    SettingsInfoRow(
        "副标题借栏（当前行）",
        when (state.carLyricMode) {
            CarLyricMode.OFF -> "未开启"
            CarLyricMode.TITLE -> "歌词作标题（锁屏标题显示歌词行）"
            CarLyricMode.SUBTITLE -> "歌词作副标题（锁屏副标题显示歌词行）"
        },
    )
    val lockScreenLyricOn = appPrefs.islandLyricEnabled &&
        state.carLyricMode != CarLyricMode.OFF
    SettingsToggleRow(
        title = "开启锁屏歌词（两条通道一起开）",
        hint = "同时打开上岛推送 + 副标题借栏；关掉则两条一起关。" +
            "单独调某一条用上面的开关/选项。锁屏播控本身的状态见上方「锁屏 / 状态栏播控状态」",
        checked = lockScreenLyricOn,
        onChange = { on ->
            AppPrefs.update { it.copy(islandLyricEnabled = on) }
            viewModel.onCarLyricMode(
                if (on) CarLyricMode.SUBTITLE else CarLyricMode.OFF,
            )
        },
    )
}

/**
 * 锁屏/状态栏播控的真实状态与引导：权限被拒、渠道被关低/关死、
 * 电池优化杀后台，任何一项都会让「歌在放、锁屏没播控」，
 * 且程序都改不了（渠道重要性只有用户能改），只能如实展示 + 跳系统设置。
 * 从系统设置回来（ON_RESUME）自动刷新，不用重进页面。
 */
@Composable
private fun NotificationHealthSection() {
    val context = LocalContext.current
    var refreshTick by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { refreshTick++ }

    // refreshTick 变化即重读系统状态（纯本地查询，零网络零重活）
    val health = remember(refreshTick) { readNotificationHealth(context) }

    SettingsSectionTitle("锁屏 / 状态栏播控状态")
    SettingsInfoRow(
        "通知权限",
        when {
            health.permissionGranted && health.notificationsEnabled -> "已允许"
            !health.permissionGranted -> "未允许（锁屏与状态栏都不会显示）"
            else -> "系统里已关闭本应用通知"
        },
    )
    SettingsInfoRow(
        "「播放控制」渠道",
        when (health.channelImportance) {
            null -> "尚未创建（播放一次后生成）"
            NotificationManager.IMPORTANCE_NONE -> "已被关成「无」，程序改不回来"
            NotificationManager.IMPORTANCE_MIN,
            NotificationManager.IMPORTANCE_LOW,
            -> "被关低，锁屏/状态栏可能不显示"
            else -> "正常"
        },
    )
    SettingsInfoRow(
        "锁屏显示",
        when (health.lockscreenVisibility) {
            null -> "渠道尚未创建（播放一次后生成）"
            Notification.VISIBILITY_PUBLIC -> "正常，锁屏可见播控"
            Notification.VISIBILITY_PRIVATE -> "被设为隐藏敏感内容，锁屏可能只显示图标"
            Notification.VISIBILITY_SECRET -> "被设为锁屏不显示，程序改不回来"
            else -> "正常"
        },
    )
    SettingsInfoRow(
        "后台运行（电池优化）",
        if (health.ignoringBatteryOptimizations) {
            "已放行，息屏不易被杀"
        } else {
            "受电池优化限制，息屏可能被杀后台"
        },
    )
    if (!health.permissionGranted &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    ) {
        TextButton(
            onClick = { permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
        ) { Text("请求通知权限") }
    }
    if (!health.notificationsEnabled || !health.permissionGranted) {
        TextButton(onClick = { openAppNotificationSettings(context) }) {
            Text("去系统设置打开通知（并允许锁屏显示）")
        }
    }
    if (health.channelImportance != null &&
        health.channelImportance < NotificationManager.IMPORTANCE_DEFAULT
    ) {
        TextButton(onClick = { openChannelNotificationSettings(context) }) {
            Text("去把「播放控制」渠道调回默认重要性")
        }
    }
    if (!health.ignoringBatteryOptimizations) {
        TextButton(onClick = { requestIgnoreBatteryOptimizations(context) }) {
            Text("允许后台运行（忽略电池优化）")
        }
    }
    // 国产 ROM 的自启动/后台开关没有统一入口、程序读不到也改不了：
    // 按厂商如实告诉用户去哪儿开什么，并给应用详情的直达入口
    val romGuide = remember { RomBackgroundGuide.forManufacturer(Build.MANUFACTURER) }
    SettingsNote(
        (romGuide.vendorLabel?.let { "本机是 $it 系统。" } ?: "") + romGuide.instruction,
    )
    TextButton(onClick = { openAppDetailsSettings(context) }) {
        Text("打开系统应用详情（手动开自启动 / 后台运行）")
    }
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
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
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
    SettingsSectionTitle("当前状态")
    SettingsInfoRow("当前音源平台", state.platform)
    SettingsNote(
        "默认匿名模式：搜索与播放不登录平台账号。" +
            "登录解锁 QQ 全量搜索与网易云个人歌单。",
    )
    SettingsNote("当前平台「${state.platform}」：${state.platformNote}")

    SettingsSectionTitle("平台登录与凭据管理")
    PlatformAccountsSection()
}

@Composable
private fun ResolverPage(state: SettingsUiState, viewModel: SettingsViewModel) {
    val tokens = LocalYieYuTokens.current

    SettingsSectionTitle("解析服务")
    SettingsTechField(
        label = "BASE_URL（解析服务地址）",
        value = state.baseUrl,
        placeholder = "c.wwwweb.top 或 http://127.0.0.1:1101（不用填结尾斜杠）",
        onChange = viewModel::onBaseUrl,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Uri,
            imeAction = ImeAction.Next,
        ),
    )
    SettingsNote(
        "用自己电脑/手机上跑的本地网关：直接填 http://127.0.0.1:1101" +
            "（局域网网关填电脑的内网地址，如 http://192.168.1.10:1101），" +
            "点下面「应用」保存后就走它，不会被远程配置覆盖，也不用开下面的开关。",
    )
    if (state.remoteOverrideBaseUrl != null) {
        SettingsNote(
            if (state.customized) {
                // 用户自定义优先：远程下发不覆盖，别再报「不生效」吓人
                "远程配置下发了地址 ${state.remoteOverrideBaseUrl}，但你已保存的自定义地址优先，" +
                    "实际使用上面填的地址"
            } else {
                "已被远程配置覆盖：实际使用 ${state.remoteOverrideBaseUrl}，这里填的地址当前不生效；" +
                    "填入自己的地址并点「应用」后，你的地址优先"
            },
        )
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "ALLOW_HTTP（允许明文 http）",
            style = MaterialTheme.typography.labelMedium,
            color = tokens.onBackgroundVariant,
            modifier = Modifier.weight(1f),
        )
        CapsuleSwitch(checked = state.allowCleartext, onCheckedChange = viewModel::onAllowCleartext)
    }
    SettingsNote(
        if (state.allowCleartext) {
            "已打开：公网 http 地址和明文直链也能连。注意公网 http 不加密，" +
                "直链可能被中间人替换；只用本地/局域网网关的话可以关掉，不影响本地网关。"
        } else {
            "这个开关只管公网 http。本地/局域网网关（127.0.0.1、localhost、" +
                "192.168.x.x 等）不用开，自动放行；只有公网地址没有 https、" +
                "只有 http 时才需要打开（明文直链可能被替换，所以默认关）。"
        },
    )
    SettingsTechField(
        label = "API_KEY（解析服务密钥）",
        value = state.apiKey,
        placeholder = "没配密钥可留空",
        onChange = viewModel::onApiKey,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Password,
            imeAction = ImeAction.Next,
        ),
        isPassword = true,
    )
    if (state.remoteOverrideApiKey) {
        SettingsNote(
            if (state.customized) {
                // 自定义网关只用用户自己的密钥，远程密钥不会发过去
                "远程配置下发了 API_KEY，但你用的是自定义解析地址，实际使用上面填的密钥，" +
                    "远程密钥不会发给你的网关"
            } else {
                "已被远程配置覆盖：实际使用远程下发的 API_KEY，这里填的密钥当前不生效；" +
                    "保存自定义解析地址后改用你填的密钥"
            },
        )
    }
    SettingsTechField(
        label = "网关卡密（QQ/酷狗等取链被要求卡密时填）",
        value = state.gatewayCardKey,
        placeholder = "自己填，应用不内置；没卡密可留空",
        onChange = viewModel::onGatewayCardKey,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Password,
            imeAction = ImeAction.Next,
        ),
        isPassword = true,
    )
    SettingsNote(
        "网关卡密加密保存在本机，不进备份、不进日志，只发给上面配置的解析网关。" +
            "留空时继续用上面的 API_KEY；点「应用」保存，「恢复默认」会清除卡密。",
    )
    SettingsNote("当前平台「${state.platform}」：${state.platformNote}")
    SettingsTechField(
        label = "KEY_HEADER（仅 LX-Source 网关用）",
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
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "KEY_IN_QUERY",
            style = MaterialTheme.typography.labelMedium,
            color = tokens.onBackgroundVariant,
            modifier = Modifier.weight(1f),
        )
        CapsuleSwitch(checked = state.keyInQuery, onCheckedChange = viewModel::onKeyInQuery)
    }
    SettingsNote(
        "上面两项只对 LX-Source 网关有用，是密钥的两种送法、二选一：" +
            "默认把 API_KEY 放请求头里（头名一般填 X-Request-Key）；" +
            "网关要求把密钥放网址里时打开 KEY_IN_QUERY，改走 ?key=，两种不会同时发。" +
            "探测和取链都按这个形态带密钥。IKUN 系不用管这两项，密钥走请求体。",
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = viewModel::save, enabled = !state.testingConnection) { Text("应用") }
        TextButton(onClick = viewModel::testConnection, enabled = !state.testingConnection) {
            if (state.testingConnection) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
                Text("测试中…")
            } else {
                Text("连接测试")
            }
        }
        TextButton(onClick = viewModel::resetApi, enabled = !state.testingConnection) {
            Text("恢复默认")
        }
    }
    SettingsInlineMessage(state, SettingsMessageAnchor.API)

    SettingsSectionTitle("解析优先级")
    ResolvePrioritySection()

    SettingsSectionTitle("播放失败时怎么办")
    FailurePolicySection(state, viewModel)

    SettingsSectionTitle("JS 自定义音源")
    CustomSourceSectionGuard()

    SettingsSectionTitle("热更新（远程配置）")
    SettingsNote("只热更配置，不热更代码")
    SettingsInfoRow("配置版本", "v${state.remoteVersion}")
    SettingsInfoRow("上次检查", state.remoteChecked)
    SettingsNote(state.remoteUrl)
    Button(onClick = viewModel::refreshRemoteConfig, enabled = !state.refreshingRemote) {
        if (state.refreshingRemote) {
            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(6.dp))
            Text("检查中…")
        } else {
            Text("检查更新")
        }
    }
    SettingsInlineMessage(state, SettingsMessageAnchor.REMOTE)
    state.remoteNote?.takeIf { it.isNotBlank() }?.let { note ->
        Text(text = note, style = MaterialTheme.typography.bodySmall, color = tokens.accent)
    }
}

// ---------------------------------------------------------------- 音乐库与存储

/**
 * 失败三步小节（入口骨架，视觉细节待预览确认后协调者再调）：
 * 大分区「账号与音源」→ 子页「第三方解析服务」→ 本小节。
 * 三步可上移排序、可开关，点了立刻落盘（SettingsViewModel.onFailurePolicy），
 * 下一首解析按新策略展开一维计划；跳歌关时停在当前歌报错不假播。
 */
@Composable
private fun FailurePolicySection(state: SettingsUiState, viewModel: SettingsViewModel) {
    val policy = state.failurePolicy.normalized()
    SettingsNote(
        "一首歌取不到链/播不动时按下面顺序处理：排前面的先展开，" +
            "跳歌排在它后面的步不执行；跳歌关掉则停在当前歌报错。",
    )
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

/**
 * 自定义源小节的入口兜底：注入/类加载异常只降级这一小节并给重试，
 * 不拖垮整个解析页。Compose 不支持 try-catch 包裹 composable 调用，
 * 所以兜底放在非 composable 层：remember 计算里先经 EntryPoint 把
 * 单例 Store 构造出来预检（失败不进组合、单例未缓存，重试会重新构造），
 * 预检通过后 ViewModel 注入的是同一已构造单例。布局期异常（如嵌套
 * 可滚动组件的无限高度测量）不在组合期抛出、任何 try-catch 都接不住，
 * 那类问题靠小节自身不做滚动容器根治，见 CustomSourceSettingsPage。
 */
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
            e.message ?: e.javaClass.simpleName
        } catch (e: LinkageError) {
            e.message ?: e.javaClass.simpleName
        }
    }
    if (error != null) {
        SettingsNote("自定义音源暂时打不开：$error。上面的解析服务与优先级不受影响。")
        TextButton(onClick = { attempt++ }) { Text("重试") }
        return
    }
    CustomSourceSettingsPage()
}

/**
 * 解析优先级：三通道拖拽排序 + 各自开关，松手落盘
 * （AppPrefs.resolveOrder），下一首解析立即按新顺序走。
 *
 * 条目只映射现有三通道，不造假通道：参考图里的「个人账号解析」
 * 就是 DIRECT 平台直连、「IKUN 解析」就是 GATEWAY 网关（BASE_URL），
 * Kaede/内置这类本 App 没有的通道不出现。每条标注真实支持平台：
 * 直连见 DirectPlayResolver 的 when 分支，网关见 SourceProtocol
 * 的 ikunPlatformOf/lxPlatformOf，自定义源见 LxProtocol.codeOf。
 *
 * 顺序语义与 ResolvePlan 一致：默认序（从没排过/拖回默认序）
 * 能用的打头（有直连的直连第一、无直连的网关第一），不行串行
 * 换网关/脚本；用户排过序则尊重排序。文案里如实写明，
 * 不把默认序说成字面从上到下。
 *
 * 拖拽实现：本节嵌在设置页 LazyColumn 的单 item 里，不能再套
 * LazyColumn，改用绝对定位槽位——每行量高后算槽位顶，拖动行
 * 原始偏移跟手（不过动画、不滞后），邻行用 animateFloatAsState
 * 平滑让位；越过邻行中线即交换预览序并扣掉邻行高度，手指下
 * 的行不跳。松手才落盘，取消拖拽回滚预览。上下移按钮保留作
 * 无障碍备选（读屏/精细操作不用拖）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResolvePrioritySection() {
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current
    val density = LocalDensity.current
    val gapPx = with(density) { 8.dp.toPx() }
    val fallbackRowPx = with(density) { 96.dp.toPx() }

    // 拖拽期状态用显式 State 持有：手势回调在 pointerInput 里读
    // .value 永远是最新值，不被组合期捕获的旧值坑
    val draggingState = remember { mutableStateOf<ResolveChannel?>(null) }
    val dragOffsetState = remember { mutableFloatStateOf(0f) }
    val previewOrderState = remember { mutableStateOf(appPrefs.resolveOrder) }
    val rowHeights = remember { mutableStateMapOf<ResolveChannel, Int>() }

    val dragging = draggingState.value
    val displayOrder = if (dragging != null) previewOrderState.value else appPrefs.resolveOrder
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
                        .zIndex(if (isDragging) 1f else 0f)
                        .onSizeChanged { rowHeights[channel] = it.height }
                        .background(
                            tokens.glassTint.copy(
                                alpha = if (isDragging) {
                                    maxOf(tokens.glassAlpha, 0.72f)
                                } else {
                                    maxOf(tokens.glassAlpha, 0.38f)
                                },
                            ),
                            YieYuShapes.medium,
                        )
                        .border(
                            width = 1.dp,
                            color = if (isDragging) tokens.accent else tokens.glassBorder,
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
                                        while (from < order.lastIndex) {
                                            val neighbor = rowHeightPx(order[from + 1]) + gapPx
                                            if (offset <= neighbor / 2f) break
                                            order[from] = order[from + 1]
                                            order[from + 1] = channel
                                            offset -= neighbor
                                            from++
                                        }
                                        while (from > 0) {
                                            val neighbor = rowHeightPx(order[from - 1]) + gapPx
                                            if (offset >= -neighbor / 2f) break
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
                                        if (order != AppPrefs.state.value.resolveOrder) {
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
                                                    if (isDragging) {
                                                        tokens.accent
                                                    } else {
                                                        tokens.onBackgroundVariant
                                                    },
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
                        SettingsNote(meta.description)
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
                                    if (i > 0) {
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
                                    if (i in 0 until order.lastIndex) {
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
                    CapsuleSwitch(
                        checked = channel !in appPrefs.resolveDisabled,
                        onCheckedChange = { enabled ->
                            AppPrefs.update { prefs ->
                                prefs.copy(
                                    resolveDisabled = if (enabled) {
                                        prefs.resolveDisabled - channel
                                    } else {
                                        prefs.resolveDisabled + channel
                                    },
                                )
                            }
                        },
                    )
                }
            }
        }
    }
    if (appPrefs.resolveDisabled.size >= ResolveChannel.entries.size) {
        SettingsNote("三个通道都关了：在线歌曲将无法解析播放，打开至少一个。")
    }
}

/** 解析通道条目文案：标题/说明/平台标注与真实支持对齐，不编造 */
private data class ResolveChannelMeta(
    val title: String,
    val description: String,
    val platforms: List<String>,
)

private fun resolveChannelMeta(channel: ResolveChannel): ResolveChannelMeta =
    when (channel) {
        ResolveChannel.DIRECT -> ResolveChannelMeta(
            title = "个人账号解析（平台直连）",
            description = "客户端直连平台官方接口取链，匿名优先、登录只作增强" +
                "（QQ 需登录，JOOX 需服务区网络+账号）；网易云/酷我不走此通道",
            platforms = listOf("QQ音乐", "酷狗", "哔哩哔哩", "汽水", "JOOX"),
        )
        ResolveChannel.GATEWAY -> ResolveChannelMeta(
            title = "IKUN / 本地网关解析",
            description = "上面的 BASE_URL 解析服务（IKUN 系或自建 LX-Source 本地网关）；" +
                "汽水仅 IKUN 系有映射且网关链加密不可播，LX 本地网关无汽水映射",
            platforms = listOf("qq", "kugou", "kuwo", "netease", "qishui"),
        )
        ResolveChannel.CUSTOM -> ResolveChannelMeta(
            title = "自定义源脚本",
            description = "LX 格式 JS 自定义音源（下方文件/在线链接导入，沙箱运行、只许联网）；" +
                "实际能解析哪些平台取决于导入的脚本声明",
            platforms = listOf("wy 网易云", "tx QQ", "kg 酷狗", "kw 酷我"),
        )
    }

@Composable
private fun LocalMusicPage(onNavigate: (SettingsPage) -> Unit) {
    val context = LocalContext.current
    val viewModel: LocalMusicViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    val visible = viewModel.visibleSongs(appPrefs)

    val dirPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) viewModel.scanDirectory(uri)
    }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.openFile(uri)
    }

    SettingsSectionTitle(tr("扫描目录", "Scan folder"))
    SettingsNote(
        "只扫你亲手授权的这一个目录（系统目录选择器，持久授权），" +
            "不申请存储权限、不扫全盘媒体库、不碰授权目录之外的文件。" +
            "扫描读标题/歌手/专辑/时长/内嵌封面，结果缓存，重启不用重扫。",
    )
    SettingsInfoRow("当前目录", state.dirLabel ?: "还没有选择")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = {
                launchFilePicker(
                    onMissingPicker = {
                        Toast.makeText(context, "这台设备没有可用的目录选择器", Toast.LENGTH_LONG)
                            .show()
                    },
                ) { dirPicker.launch(null) }
            },
            enabled = !state.scanning,
        ) {
            Text(
                when {
                    state.scanning -> "扫描中…"
                    state.dirLabel == null -> "选择目录并扫描"
                    else -> "更换目录"
                },
            )
        }
        if (state.dirLabel != null) {
            TextButton(onClick = viewModel::rescan, enabled = !state.scanning) {
                Text("重新扫描")
            }
            TextButton(onClick = viewModel::clearDirectory) { Text("取消授权") }
        }
    }
    if (state.scanning) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(6.dp))
            Text("正在扫描音频文件…", style = MaterialTheme.typography.bodySmall)
        }
    }

    SettingsSectionTitle(tr("过滤", "Filters"))
    Text("最短时长", style = MaterialTheme.typography.bodyMedium)
    CapsuleSegmented(
        options = listOf("不限", "30 秒", "60 秒"),
        selectedIndex = listOf(0, 30, 60).indexOf(appPrefs.localMinDurationSec)
            .coerceAtLeast(0),
        onSelect = { index ->
            AppPrefs.update {
                it.copy(localMinDurationSec = listOf(0, 30, 60)[index])
            }
        },
    )
    SettingsToggleRow(
        title = "仅无损格式",
        hint = "只显示 flac/wav/ape/alac/dsd/aiff；过滤即时生效，不用重扫",
        checked = appPrefs.localLosslessOnly,
        onChange = { value -> AppPrefs.update { it.copy(localLosslessOnly = value) } },
    )

    SettingsSectionTitle(
        tr("本地歌曲（${visible.size} 首）", "Local songs (${visible.size})"),
    )
    state.message?.let { message ->
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = LocalYieYuTokens.current.accent,
            modifier = Modifier.clickable { viewModel.consumeMessage() },
        )
    }
    if (visible.isEmpty()) {
        SettingsNote(
            if (state.songs.isEmpty()) {
                "还没有本地歌曲：选目录扫描，或打开单个音频文件。"
            } else {
                "过滤后没有歌曲（共 ${state.songs.size} 首），放宽上面的过滤试试。"
            },
        )
    }
    visible.forEachIndexed { index, song ->
        LocalSongRow(
            song = song,
            onPlay = { viewModel.playAt(visible, index) },
            onRemove = { viewModel.remove(song) },
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = {
            launchFilePicker(
                onMissingPicker = {
                    Toast.makeText(context, "这台设备没有可用的文件选择器", Toast.LENGTH_LONG)
                        .show()
                },
            ) {
                // DSD 常被标成 octet-stream，一并放行（选错文件会如实报错）
                filePicker.launch(arrayOf("audio/*", "application/octet-stream"))
            }
        }) { Text("打开单个音频文件") }
        if (state.songs.isNotEmpty()) {
            TextButton(onClick = viewModel::clearList) { Text("清空列表") }
        }
    }
    SettingsNote(
        "在文件管理器里点音频文件也可以用本 App 打开播放（只读那一个文件）。" +
            "移除/清空只动列表，不删文件本身。已下载的歌曲在下载页管理。",
    )
    DuplicateSongsSection(
        localSongs = state.songs,
        onRemoveLocal = viewModel::remove,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { onNavigate(SettingsPage.DOWNLOAD) }) { Text("下载设置") }
        TextButton(onClick = { onNavigate(SettingsPage.CACHE) }) { Text("缓存设置") }
    }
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
            SettingsNote(localSongSubtitle(song))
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
        if (uri == null) return@rememberLauncherForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val taken = runCatching {
            context.contentResolver.takePersistableUriPermission(uri, flags)
        }.isSuccess
        if (!taken) {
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

    SettingsSectionTitle("下载路径")
    SettingsInfoRow("当前下载目录", state.downloadDirLabel ?: "还没有选择下载目录")
    SettingsNote("走系统目录选择器授权，不需要存储权限；下载页选的也是同一个目录。")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = {
            launchFilePicker(
                onMissingPicker = {
                    Toast.makeText(context, "这台设备没有可用的目录选择器", Toast.LENGTH_LONG).show()
                },
            ) { dirPicker.launch(null) }
        }) { Text(if (state.downloadDirLabel == null) "选择下载目录" else "更换目录") }
        if (state.downloadDirLabel != null) {
            TextButton(onClick = { viewModel.onDownloadDir(null, null) }) { Text("清除") }
        }
    }

    SettingsSectionTitle("下载音质")
    SettingsNote(
        "与播放音质完全独立：播放切档不影响下载，下载设高档也不费播放流量。" +
            "这里是默认音质，也是歌曲三点菜单里「上次选择」的那一份——" +
            "在菜单里选了哪档，这里就变成哪档；「下载全部」按这里的档位入队。" +
            "只影响之后入队的下载；服务端实际给的档位会在下载列表如实显示",
    )
    CapsuleSegmented(
        options = AudioQuality.entries.map { it.label },
        selectedIndex = AudioQuality.entries.indexOf(state.downloadQuality),
        onSelect = { viewModel.onDownloadQuality(AudioQuality.entries[it]) },
    )
    SettingsInlineMessage(state, SettingsMessageAnchor.DOWNLOAD)

    SettingsSectionTitle("文件命名与下载规则")
    SettingsNote(
        "命名模板只影响之后开始的下载，已下载/已命名的文件不改名（断点续传要对上原文件）。" +
            "文件名末尾恒带 [平台-id 音质] 唯一后缀，防同名不同歌、同一首不同音质互相覆盖。",
    )
    CapsuleSegmented(
        options = DownloadNameTemplate.entries.map { it.label },
        selectedIndex = DownloadNameTemplate.entries.indexOf(state.downloadRules.nameTemplate),
        onSelect = {
            viewModel.onDownloadRules(
                state.downloadRules.copy(nameTemplate = DownloadNameTemplate.entries[it]),
            )
        },
    )
    SettingsNote("同时下载几首：弱网建议 1 首，多开会互相抢带宽。调大后排队任务立即开跑。")
    CapsuleSegmented(
        options = listOf("1 首", "2 首", "3 首"),
        selectedIndex = state.downloadRules.maxConcurrent - 1,
        onSelect = {
            viewModel.onDownloadRules(state.downloadRules.copy(maxConcurrent = it + 1))
        },
    )
    SettingsToggleRow(
        title = "仅 WiFi / 有线下载",
        hint = "在移动网络下排队等待，WiFi 回来自动开始；在任务开始时判定，" +
            "已经开始下载的不会中途掐断。暂停、继续、重试仍在下载页操作",
        checked = state.downloadRules.wifiOnly,
        onChange = { viewModel.onDownloadRules(state.downloadRules.copy(wifiOnly = it)) },
    )
}

@Composable
private fun CachePage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onClearCacheRequest: () -> Unit,
    onDeleteDownloadsRequest: () -> Unit,
) {
    SettingsSectionTitle("缓存占用")
    val usage = state.cacheUsage
    if (usage == null) {
        SettingsNote("正在统计…")
    } else {
        SettingsInfoRow("播放缓存", "${formatSettingsBytes(usage.playbackBytes)}（流式播放无磁盘缓存）")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "播放链接缓存",
                    style = MaterialTheme.typography.bodyMedium,
                    color = LocalYieYuTokens.current.onBackground,
                )
                SettingsNote(
                    "内存中现有 ${state.cachedUrls} 条（直链寿命按分钟算，超时自动重新解析）",
                )
            }
            TextButton(onClick = viewModel::clearUrlCache) { Text("清空") }
        }
        SettingsInlineMessage(state, SettingsMessageAnchor.URL_CACHE)
        SettingsInfoRow(
            "智能离线缓存",
            "${formatSettingsBytes(usage.smartBytes)}（在下载页「智能缓存」板块管理）",
        )
        SettingsInfoRow("封面缓存", formatSettingsBytes(usage.coverBytes))
        SettingsInfoRow(
            "下载文件",
            "${formatSettingsBytes(usage.downloadBytes)} · ${usage.downloadFileCount} 个文件",
        )
        SettingsInfoRow("其他缓存", formatSettingsBytes(usage.otherBytes))
        SettingsInfoRow("可清理缓存合计", formatSettingsBytes(usage.totalCacheBytes))
        if (usage.activeDownloadCount > 0) {
            SettingsNote("${usage.activeDownloadCount} 个下载排队/进行中/暂停中，清理不会碰它们的文件")
        }
    }

    SettingsSectionTitle("缓存清理")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = onClearCacheRequest,
            enabled = !state.clearingCache,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.tertiary,
            ),
        ) {
            if (state.clearingCache) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
                Text("清理中…")
            } else {
                Text("清理缓存")
            }
        }
        TextButton(
            onClick = onDeleteDownloadsRequest,
            enabled = !state.deletingDownloads &&
                (state.cacheUsage?.finishedDownloadCount ?: 0) > 0,
        ) {
            if (state.deletingDownloads) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
                Text("删除中…")
            } else {
                Text("删除已完成下载")
            }
        }
    }
    SettingsNote(
        "清理缓存 = 链接缓存 + 封面/图片缓存 + 其他缓存 + 搜索历史，" +
            "不删下载文件；删下载文件单独确认，只删已完成的",
    )
    SettingsInlineMessage(state, SettingsMessageAnchor.CACHE)

    SettingsSectionTitle("缓存上限")
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    val limitOptions = listOf(0, 100, 300, 500, 1024)
    CapsuleSegmented(
        options = listOf("不限", "100MB", "300MB", "500MB", "1GB"),
        selectedIndex = limitOptions.indexOf(appPrefs.cacheLimitMb).coerceAtLeast(0),
        onSelect = { index -> viewModel.onCacheLimitMb(limitOptions[index]) },
    )
    SettingsNote(
        "上限只管可清理缓存（封面/图片/其他），不含下载文件。" +
            "改完立即执行淘汰，之后每次启动也会自动执行一次：" +
            "先删最旧的其他缓存，还超就整清图片/封面缓存（保留当前曲封面）。" +
            "播放是流式无磁盘缓存，不占这份上限。",
    )
    if (appPrefs.cacheLimitMb > 0 && usage != null) {
        SettingsInfoRow(
            "当前 / 上限",
            "${formatSettingsBytes(usage.totalCacheBytes)} / ${appPrefs.cacheLimitMb}MB",
        )
    }
    // 字体/视频壁纸/主题残留/崩溃日志的占用与清理（filesDir，与缓存分开管）
    StorageCleanupSection()

    SettingsSectionTitle("网页数据")
    SettingsNote(
        "网页数据：平台登录的 Cookie 加密存在本机，清缓存不会清登录态；" +
            "要清某个平台的登录数据，在「平台账号登录」里退出登录即彻底删除。",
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
        if (uri == null) return@rememberLauncherForActivityResult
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
            message = if (result.isSuccess) {
                "备份已导出"
            } else {
                "导出失败：${result.exceptionOrNull()?.message}"
            }
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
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
                    message = it.message ?: "导入失败"
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }
        }
    }

    SettingsSectionTitle("导出")
    SettingsNote(
        "把收藏、歌单、最近播放、播放/音效设置与预设（含头追踪/个人HRTF/动态范围扩展/房间EQ与档案/IR来源）、" +
            "主题与字体选择、问候昵称、界面与桌面歌词（含版式/对齐/第二行）、" +
            "番茄专注设置与记录、流量历史聚合、敲击切歌与空间声场、智能缓存/音乐闹钟/歌词校准设置导出为单个文件；" +
            "导入的 IR 文件会内嵌（单个≤4MB、总量≤8MB，超限的跳过并在导入预览里明示）；" +
            "文件带格式版本与校验和，损坏会被拒绝。与资料库页的备份是同一份数据。",
    )
    SettingsNote(
        "不会导出：解析服务地址与密钥、网关卡密、cookie/登录态、背景图/视频壁纸/字体文件、" +
            "下载任务与目录授权、播放队列、听歌统计、智能缓存与录音文件本体。",
    )
    Button(
        onClick = {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.CHINA).format(Date())
            launchFilePicker(
                onMissingPicker = { message = "这台设备没有可用的文件选择器，无法导出" },
            ) { exportLauncher.launch("yieyu-backup-$stamp.json") }
        },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
    ) { Text("导出备份文件") }

    SettingsSectionTitle("恢复")
    SettingsNote("导入时先预览内容，再选合并还是覆盖。")
    OutlinedButton(
        onClick = {
            launchFilePicker(
                onMissingPicker = { message = "这台设备没有可用的文件选择器，无法导入" },
            ) { importLauncher.launch(arrayOf("*/*")) }
        },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
    ) { Text("从备份文件导入") }
    if (busy) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("处理中…", style = MaterialTheme.typography.bodySmall, color = tokens.onBackground)
        }
    }
    message?.let {
        Text(it, style = MaterialTheme.typography.bodyMedium, color = tokens.accent)
    }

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
                        message = if (chosen == BackupImportStrategy.MERGE) {
                            "已合并导入备份"
                        } else {
                            "已覆盖恢复备份"
                        }
                        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                    }
                    .onFailure { message = it.message ?: "导入失败" }
            },
        )
    }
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

/**
 * 备份预览清单文案：固定行 + 条件行声明式清单（顺序即展示顺序）。
 * 尾换行与旧 buildString 一致：每行 appendLine 结尾，唯视频壁纸行
 * 是 append 无尾换行。
 */
private fun backupPreviewText(preview: BackupPreview): String {
    fun has(label: String, present: Boolean): String =
        "$label ${if (present) "有" else "无"}"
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
        postfix = if (preview.hasVideoWallpaper) "" else "\n",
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
    SettingsSectionTitle("网络")
    SettingsInfoRow(
        "当前网络",
        if (state.meteredNetwork) "计费网络" else "非计费网络（WiFi 等）",
    )
    SettingsNote("省流量封顶在播放设置；明文 http 放行在第三方解析服务（ALLOW_HTTP）。")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { onNavigate(SettingsPage.PLAYBACK) }) { Text("播放设置") }
        TextButton(onClick = { onNavigate(SettingsPage.RESOLVER) }) { Text("解析服务") }
    }

    SettingsSectionTitle("文件选择器")
    SettingsNote(
        "背景图、下载目录、备份文件都走系统文件/相册选择器授权，" +
            "不需要存储权限；相册选图不可用的机型会自动降级为文件选图。",
    )
}

/**
 * 版本更新检查：查 GitHub Releases 最新版。
 * 有新版只提示 + 跳转发布页，绝不自动下载安装；无新版/失败如实文案。
 */
@Composable
private fun UpdateCheckSection(currentVersionName: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<UpdateCheckResult?>(null) }

    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Button(
            onClick = {
                checking = true
                result = null
                scope.launch {
                    result = UpdateChecker.check(currentVersionName)
                    checking = false
                }
            },
            enabled = !checking,
        ) {
            if (checking) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
                Text("检查中…")
            } else {
                Text(tr("检查更新", "Check for updates"))
            }
        }
        TextButton(onClick = {
            runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(UpdateChecker.RELEASES_PAGE)),
                )
            }
        }) { Text("发布页") }
    }
    when (val r = result) {
        is UpdateCheckResult.NewVersion -> {
            Text(
                "有新版本 ${r.tag}（当前 $currentVersionName）",
                style = MaterialTheme.typography.bodyMedium,
                color = LocalYieYuTokens.current.accent,
            )
            if (r.notes.isNotBlank()) {
                SettingsNote(r.notes.take(500))
            }
            Button(onClick = {
                runCatching {
                    context.startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse(r.downloadUrl ?: r.pageUrl),
                        ),
                    )
                }.onFailure {
                    Toast.makeText(context, "打不开浏览器", Toast.LENGTH_LONG).show()
                }
            }) {
                Text(
                    when (r.assetName) {
                        null -> "去发布页下载"
                        else -> "下载适合本机架构的包"
                    },
                )
            }
            SettingsNote(
                when (val assetName = r.assetName) {
                    null -> "发布页没找到适合本机架构的包，去发布页自己核对架构再装；不自动下载安装。"
                    else -> "已按本机架构选好 $assetName，只跳转下载，不自动安装。"
                },
            )
        }
        is UpdateCheckResult.UpToDate -> SettingsNote(
            "已是最新版本（GitHub 最新 ${r.latestTag}，当前 $currentVersionName）。",
        )
        is UpdateCheckResult.Failed -> SettingsNote(r.reason)
        null -> Unit
    }
}

@Composable
private fun AboutPage(state: SettingsUiState, onNavigate: (SettingsPage) -> Unit) {
    val context = LocalContext.current
    val version = remember(context) {
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION") info.versionCode.toLong()
            }
            "${info.versionName ?: "未知"}（$code）"
        }.getOrDefault("未知")
    }

    SettingsSectionTitle("应用信息")
    SettingsInfoRow("版本", version)
    SettingsInfoRow("当前音源平台", state.platform)
    SettingsInfoRow("API 来源", if (state.customized) "自定义（设置页）" else "打包默认")
    SettingsInfoRow("已收藏", "${state.favorites} 首")

    SettingsSectionTitle("版本更新与公告")
    UpdateCheckSection(currentVersionName = version.substringBefore("（"))
    TextButton(onClick = { onNavigate(SettingsPage.RESOLVER) }) { Text("去检查远程配置") }
    val note = state.remoteNote?.takeIf { it.isNotBlank() }
    if (note != null) {
        SettingsInfoRow("公告", note)
    } else {
        SettingsUnavailableRow(
            title = "公告",
            reason = "当前没有公告（远程配置下发公告时会显示在这里）。",
        )
    }

    SettingsSectionTitle("形式化验证")
    SettingsNote("出包前必过门禁：TLA+、Kani、CBMC 三条证明全绿才出包。")
    TextButton(onClick = { onNavigate(SettingsPage.FORMAL_REPORT) }) {
        Text("查看形式化验证报告（离线可看）")
    }

    // 隐私/许可/崩溃日志（LegalSettings.kt）：与实现逐条对齐的真实内容
    PrivacyPolicySection()
    OpenSourceLicensesSection()
    CrashLogSection()
}
