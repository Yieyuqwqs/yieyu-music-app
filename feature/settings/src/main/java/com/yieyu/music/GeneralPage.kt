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
internal fun GeneralPage(state: SettingsUiState, onNavigate: (SettingsPage) -> Unit) {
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
