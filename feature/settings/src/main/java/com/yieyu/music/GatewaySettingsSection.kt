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


/** 夜雨解析设置展开区：内置服务直接用，自定义网关可选。 */
@Composable
internal fun GatewaySettingsSection(state: SettingsUiState, viewModel: SettingsViewModel) {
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
