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
internal fun ResolverPage(state: SettingsUiState, viewModel: SettingsViewModel) {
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
