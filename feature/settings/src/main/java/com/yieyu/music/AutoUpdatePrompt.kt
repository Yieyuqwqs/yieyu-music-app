package com.yieyu.music

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.tr
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch

/** 每进程只自动查一次：热启动/旋转不重复查，冷启动才再查。 */
private val autoUpdateChecked = AtomicBoolean(false)

/** 打开软件自动检查更新：只有确凿有新包才弹窗，
 * 无更新/检查失败/比不出新旧一律安静，不打扰听歌。
 * 下载走软件内下载加校验，与设置页手动检查同一条路。 */
@Composable
fun AutoUpdatePrompt() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var found by remember {
        mutableStateOf<UpdateCheckResult.NewVersion?>(null)
    }
    var downloading by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }
    var note by remember { mutableStateOf<String?>(null) }
    var readyFile by remember { mutableStateOf<File?>(null) }

    LaunchedEffect(Unit) {
        autoUpdateChecked.compareAndSet(false, true).takeIf { it }
            ?: return@LaunchedEffect
        found = when (val result = UpdateChecker.check("")) {
            is UpdateCheckResult.NewVersion ->
                result.takeUnless { it.comparisonUnknown }
            else -> null
        }
    }

    val update = found ?: return
    AlertDialog(
        onDismissRequest = { found = null },
        title = { Text(tr("有新包", "Update available")) },
        text = {
            Column {
                Text(
                    when (val remoteRun = update.remoteRun) {
                        null -> tr(
                            "有新版本 ${update.tag}",
                            "New version ${update.tag}",
                        )
                        else -> tr(
                            "新包 #$remoteRun（当前 #${update.currentRun}）",
                            "Build #$remoteRun (current #${update.currentRun})",
                        )
                    },
                )
                update.assetName?.let { assetName ->
                    Spacer(Modifier.height(8.dp))
                    Text(assetName)
                }
                note?.let { text ->
                    Spacer(Modifier.height(8.dp))
                    Text(text)
                }
                when {
                    downloading -> {
                        Spacer(Modifier.height(12.dp))
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    else -> Unit
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !downloading,
                onClick = {
                    when (val file = readyFile) {
                        null -> scope.launch {
                            downloading = true
                            progress = 0f
                            note = null
                            when (val url = update.downloadUrl) {
                                null -> note = tr(
                                    "没找到适合本机架构的直链，去设置里检查更新核对",
                                    "No package for this device; check in Settings",
                                )
                                else -> when (
                                    val outcome = UpdateDownloader.download(
                                        context, url, update.assetName,
                                        update.sha256,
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
                                        note = tr(
                                            "下载完成，校验通过",
                                            "Downloaded and verified",
                                        )
                                        UpdateDownloader.install(
                                            context, outcome.file,
                                        )?.let { note = it }
                                    }
                                    is UpdateDownloadResult.Failed ->
                                        note = outcome.reason
                                }
                            }
                            downloading = false
                        }
                        else -> UpdateDownloader.install(context, file)
                            ?.let { note = it }
                    }
                },
            ) {
                Text(
                    when {
                        downloading ->
                            tr(
                                "下载中 ${(progress * 100).toInt()}%",
                                "Downloading ${(progress * 100).toInt()}%",
                            )
                        readyFile != null -> tr("安装新版", "Install")
                        else -> tr("软件内下载", "Download in app")
                    },
                )
            }
        },
        dismissButton = {
            TextButton(onClick = { found = null }) {
                Text(tr("稍后", "Later"))
            }
        },
    )
}
