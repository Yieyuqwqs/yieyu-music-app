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
internal fun InterfacePage(onNavigate: (SettingsPage) -> Unit, externalPages: SettingsExternalPages) {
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
