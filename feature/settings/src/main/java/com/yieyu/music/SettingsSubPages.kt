package com.yieyu.music

import android.content.ActivityNotFoundException
import androidx.compose.runtime.Composable
import kotlinx.coroutines.launch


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
