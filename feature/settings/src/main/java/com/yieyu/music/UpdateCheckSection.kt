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
