package com.yieyu.music

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.launch
import com.yieyu.core.ui.tr
import com.yieyu.core.ui.SettingsNote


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
