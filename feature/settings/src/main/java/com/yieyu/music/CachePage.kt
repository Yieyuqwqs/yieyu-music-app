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
internal fun CachePage(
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
