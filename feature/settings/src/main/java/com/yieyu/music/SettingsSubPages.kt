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

// ---------------------------------------------------------------- 通用与个性化
