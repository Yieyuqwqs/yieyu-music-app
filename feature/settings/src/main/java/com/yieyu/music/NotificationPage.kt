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
internal fun NotificationPage(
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
