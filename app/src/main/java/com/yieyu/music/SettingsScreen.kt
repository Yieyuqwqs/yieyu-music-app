package com.yieyu.music

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import com.yieyu.core.ui.GlassSurface

/** 极客风设置页：等宽字体 + 玻璃卡片 */
@Composable
fun SettingsRoute(viewModel: SettingsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    // 消息显示 4 秒后自动消失（以前是立刻 consume，等于闪一下就没了）
    LaunchedEffect(state.message) {
        if (state.message != null) {
            delay(4_000)
            viewModel.consumeMessage()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
    ) {
        Text(
            text = "设置",
            style = MaterialTheme.typography.displaySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
        )
        Text(
            text = "# 解析服务 · 运行时配置（只管取直链）",
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(bottom = 12.dp),
        )

        state.message?.let { msg ->
            GlassSurface(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "» $msg",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(12.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
        }

        GlassSurface(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TechField(
                    label = "BASE_URL（解析服务地址）",
                    value = state.baseUrl,
                    placeholder = "c.wwwweb.top（不用填结尾斜杠）",
                    onChange = viewModel::onBaseUrl,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "ALLOW_HTTP（允许明文 http）",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = state.allowCleartext,
                        onCheckedChange = viewModel::onAllowCleartext,
                    )
                }
                if (!state.allowCleartext) {
                    Text(
                        text = "» 默认只允许 https：明文直链可能被替换，自建免证书网关才需要打开",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TechField(
                    label = "API_KEY（网关密钥，仅 LX-Source 类服务用）",
                    value = state.apiKey,
                    placeholder = "IKM-xxxx-xxxx（没网关可留空）",
                    onChange = viewModel::onApiKey,
                )
                TechField(
                    label = "AUTHST（卡密：QQ / 酷狗 / 酷我需要，网易云不需要）",
                    value = state.authst,
                    placeholder = "没卡密就留空，网易云照样能放",
                    onChange = viewModel::onAuthst,
                )
                Text(
                    text = if (state.platformNeedsAuthst) {
                        "» 当前平台「${state.platform}」取链要卡密，没填会直接告诉你，不会静默失败"
                    } else {
                        "» 当前平台「${state.platform}」不需要卡密"
                    },
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (state.platformNeedsAuthst) {
                        MaterialTheme.colorScheme.tertiary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                TechField(
                    label = "KEY_HEADER（仅 LX-Source 网关用）",
                    value = state.keyHeader,
                    placeholder = "X-Request-Key",
                    onChange = viewModel::onKeyHeader,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "KEY_IN_QUERY",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = state.keyInQuery, onCheckedChange = viewModel::onKeyInQuery)
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = viewModel::save) { Text("应用") }
                    TextButton(onClick = viewModel::testConnection) { Text("三层自检") }
                    TextButton(onClick = viewModel::testAuthst) { Text("验证卡密") }
                    TextButton(onClick = viewModel::resetApi) { Text("恢复默认") }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        GlassSurface(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InfoRow("当前音源平台", state.platform)
                InfoRow("API 来源", if (state.customized) "自定义（设置页）" else "打包默认")
                InfoRow("已收藏", "${state.favorites} 首")
                InfoRow("C/C++ 引擎", state.native)

                val context = androidx.compose.ui.platform.LocalContext.current
                TextButton(onClick = { viewModel.runDeviceReport(context) }) {
                    Text("真机自检 → 导出报告到下载目录")
                }
                Text(
                    text = "会检查 so 加载 / FFT / 抽头 / 味精 / EQ / 系统采样率，" +
                        "结果写到 Download/yieyu-report-*.txt。没有 adb 时这就是体检单。",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }


        Spacer(Modifier.height(12.dp))

        GlassSurface(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("播放设置", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "改完立刻生效，不用点应用",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ToggleRow(
                    title = "播放失败自动跳过",
                    hint = "彻底取不到链的歌自动跳下一首（单曲循环 / 队列只有一首时不跳）",
                    checked = state.autoSkipOnError,
                    onChange = viewModel::onAutoSkipOnError,
                )
                ToggleRow(
                    title = "其他应用播放时暂停",
                    hint = "关掉 = 共同播放，不抢音频焦点（和别的 App 一起响）",
                    checked = state.shareAudioFocus,
                    onChange = viewModel::onShareAudioFocus,
                )
                ToggleRow(
                    title = "启动后自动播放",
                    hint = "冷启动接着播上次那首（默认只恢复队列，不自动出声）",
                    checked = state.autoPlayOnStart,
                    onChange = viewModel::onAutoPlayOnStart,
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        GlassSurface(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("缓存", style = MaterialTheme.typography.titleSmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("播放链接缓存", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "现有 ${state.cachedUrls} 条（直链寿命按分钟算，超时自动重新解析）",
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = viewModel::clearUrlCache) { Text("清空") }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        GlassSurface(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("热更新（远程配置）", style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = "只热更配置，不热更代码",
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Button(onClick = viewModel::refreshRemoteConfig) { Text("检查更新") }
                }
                InfoRow("配置版本", "v${state.remoteVersion}")
                InfoRow("上次检查", state.remoteChecked)
                Text(
                    text = state.remoteUrl,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                )
                state.remoteNote?.takeIf { it.isNotBlank() }?.let { note ->
                    Text(
                        text = "» $note",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        GlassSurface(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("清理缓存", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = "图片缓存 + 搜索历史",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(
                    onClick = viewModel::clearCache,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.tertiary,
                    ),
                ) { Text("清空") }
            }
        }

        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun TechField(
    label: String,
    value: String,
    placeholder: String,
    onChange: (String) -> Unit,
) {
    Column {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            placeholder = {
                Text(placeholder, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            },
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = Color.White.copy(alpha = 0.42f),
                unfocusedContainerColor = Color.White.copy(alpha = 0.28f),
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    hint: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = hint,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
