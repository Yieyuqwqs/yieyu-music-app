package com.yieyu.music

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.CarLyricMode
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.ui.CapsuleSegmented
import com.yieyu.core.ui.CapsuleSwitch
import com.yieyu.core.ui.GlassSurface

/**
 * 设置页：按 账号 / 外观 / 播放 / 音效 / 下载 / 解析服务 / 关于 分组。
 * 极客风：等宽字体 + 玻璃卡片。所有原有设置项都保留，只是归组。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsRoute(viewModel: SettingsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    // 进页面刷新只读字段（平台/收藏数/远程配置/缓存占用），不抹未保存的输入
    LaunchedEffect(viewModel) { viewModel.refresh() }

    // 消息显示 4 秒后自动消失；以序号为键，同文案连发也能重置计时；
    // 进行中的提示（自检/拉取）不自动消失，等结果消息替换
    LaunchedEffect(state.messageSeq) {
        if (state.message != null && state.messageAutoDismiss) {
            delay(4_000)
            viewModel.consumeMessage(state.messageSeq)
        }
    }

    var showClearCacheConfirm by rememberSaveable { mutableStateOf(false) }
    var showDeleteDownloadsConfirm by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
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
            text = "# 账号 · 外观 · 播放 · 音效 · 下载 · 解析服务 · 关于",
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(bottom = 12.dp),
        )

        // 有锚点的消息就近显示在对应卡片里；页顶只留通用消息
        state.message?.takeIf { state.messageAnchor == null }?.let { msg ->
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

        // ------------------------------------------------------------ 账号
        SettingsGroupTitle("账号")
        GlassSurface(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InfoRow("当前音源平台", state.platform)
                Text(
                    text = "默认匿名模式：搜索与播放不登录平台账号。" +
                        "平台账号登录在下方「平台账号」分组（外观之后），" +
                        "登录解锁 QQ 全量搜索与网易云个人歌单。",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "» 当前平台「${state.platform}」：${state.platformNote}",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // ------------------------------------------------------------ 外观
        SettingsGroupTitle("外观")
        AppearanceSettingsSection()

        Spacer(Modifier.height(12.dp))

        // 歌词字体与桌面歌词（独立 composable，归外观/歌词分组）
        LyricAppearanceSettingsSection()

        Spacer(Modifier.height(12.dp))

        DesktopLyricSettingsSection()

        // ------------------------------------------------------------ 平台账号
        SettingsGroupTitle("平台账号")
        PlatformAccountsSection()

        // ------------------------------------------------------------ 播放
        SettingsGroupTitle("播放")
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
                ToggleRow(
                    title = "无缝播放",
                    hint = "提前解析下一首直链并预缓冲，切歌不停顿（倍速/变调/淡化在播放页调音面板）",
                    checked = state.gaplessEnabled,
                    onChange = viewModel::onGaplessEnabled,
                )
                // 蓝牙 / 车载歌词：借 metadata 栏位写当前歌词行
                Text(
                    text = "蓝牙 / 车载歌词",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 10.dp),
                )
                Text(
                    text = "把当前歌词行写进蓝牙/车机会话信息。车机和耳机没有歌词栏，只能借标题/副标题栏；" +
                        "到底显不显示、显示哪一栏取决于车机/耳机的协议与固件，本机只能保证写进去且不刷爆蓝牙。" +
                        "通知栏不受影响，仍显示歌名与歌手",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                CapsuleSegmented(
                    options = CarLyricMode.entries.map { it.label },
                    selectedIndex = CarLyricMode.entries.indexOf(state.carLyricMode),
                    onSelect = { viewModel.onCarLyricMode(CarLyricMode.entries[it]) },
                )
                // 省流量模式：计费网络封顶播放音质
                ToggleRow(
                    title = "省流量模式",
                    hint = "计费网络（移动数据/计费热点）上自动把播放音质封顶到下面档位，" +
                        "回 WiFi 自动恢复你选的档位；不打断正在播的这首，下一首生效",
                    checked = state.dataSaverEnabled,
                    onChange = viewModel::onDataSaverEnabled,
                )
                if (state.dataSaverEnabled) {
                    Text(
                        text = "计费网络音质上限",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    CapsuleSegmented(
                        options = AudioQuality.entries.map { it.label },
                        selectedIndex = AudioQuality.entries.indexOf(state.dataSaverQuality),
                        onSelect = { viewModel.onDataSaverQuality(AudioQuality.entries[it]) },
                    )
                }
                InfoRow(
                    "当前网络",
                    when {
                        state.dataSaverActive ->
                            "计费网络 · 省流量封顶中（上限 ${state.dataSaverQuality.label}）"
                        state.meteredNetwork -> "计费网络"
                        else -> "非计费网络（WiFi 等）"
                    },
                )
                InlineMessage(state, SettingsMessageAnchor.PLAYBACK)
            }
        }

        // ------------------------------------------------------------ 音效
        SettingsGroupTitle("音效")
        GlassSurface(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("音效状态", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "EQ / 混响 / 环绕 / Vinyl / Hi-Res 在播放页调音面板调，" +
                        "参数已持久化，重启 App 自动恢复（HRTF 除外，见下）",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                InfoRow("当前音效", state.effectSummary)
                InfoRow("主增益", "${state.masterGainPercent}%")
                if (state.hrtfPendingRestore) {
                    Text(
                        text = "» HRTF 上次关 App 时开着，重启后没有自动恢复" +
                            "（传感器与耳机状态每次不同），需要的话在播放页调音面板手动打开",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                ToggleRow(
                    title = "响度均衡",
                    hint = "按每首歌实际电平慢速拉平音量，目标响度在播放页调音面板调",
                    checked = state.loudnessEnabled,
                    onChange = viewModel::onLoudnessEnabled,
                )
                InlineMessage(state, SettingsMessageAnchor.EFFECTS)
            }
        }

        // ------------------------------------------------------------ 下载
        SettingsGroupTitle("下载")
        GlassSurface(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("下载音质", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "与播放音质完全独立：播放切档不影响下载，下载设高档也不费播放流量。" +
                        "只影响之后入队的下载；服务端实际给的档位会在下载列表如实显示",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                CapsuleSegmented(
                    options = AudioQuality.entries.map { it.label },
                    selectedIndex = AudioQuality.entries.indexOf(state.downloadQuality),
                    onSelect = { viewModel.onDownloadQuality(AudioQuality.entries[it]) },
                )
                InlineMessage(state, SettingsMessageAnchor.DOWNLOAD)
            }
        }

        Spacer(Modifier.height(12.dp))

        GlassSurface(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("缓存占用", style = MaterialTheme.typography.titleSmall)
                val usage = state.cacheUsage
                if (usage == null) {
                    Text(
                        text = "正在统计…",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    InfoRow(
                        "播放缓存",
                        "${formatBytes(usage.playbackBytes)}（流式播放无磁盘缓存）",
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("播放链接缓存", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "内存中现有 ${state.cachedUrls} 条（直链寿命按分钟算，超时自动重新解析）",
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = viewModel::clearUrlCache) { Text("清空") }
                    }
                    InlineMessage(state, SettingsMessageAnchor.URL_CACHE)
                    InfoRow("封面缓存", formatBytes(usage.coverBytes))
                    InfoRow(
                        "下载文件",
                        "${formatBytes(usage.downloadBytes)} · ${usage.downloadFileCount} 个文件",
                    )
                    InfoRow("其他缓存", formatBytes(usage.otherBytes))
                    InfoRow("可清理缓存合计", formatBytes(usage.totalCacheBytes))
                    if (usage.activeDownloadCount > 0) {
                        Text(
                            text = "» ${usage.activeDownloadCount} 个下载排队/进行中/暂停中，" +
                                "清理不会碰它们的文件",
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { showClearCacheConfirm = true },
                        enabled = !state.clearingCache,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.tertiary,
                        ),
                    ) {
                        if (state.clearingCache) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("清理中…")
                        } else {
                            Text("清理缓存")
                        }
                    }
                    TextButton(
                        onClick = { showDeleteDownloadsConfirm = true },
                        enabled = !state.deletingDownloads &&
                            (state.cacheUsage?.finishedDownloadCount ?: 0) > 0,
                    ) {
                        if (state.deletingDownloads) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("删除中…")
                        } else {
                            Text("删除已完成下载")
                        }
                    }
                }
                Text(
                    text = "清理缓存 = 链接缓存 + 封面/图片缓存 + 其他缓存 + 搜索历史，" +
                        "不删下载文件；删下载文件单独确认，只删已完成的",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                InlineMessage(state, SettingsMessageAnchor.CACHE)
            }
        }


        // ------------------------------------------------------------ 解析服务
        SettingsGroupTitle("解析服务")
        GlassSurface(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TechField(
                    label = "BASE_URL（解析服务地址）",
                    value = state.baseUrl,
                    placeholder = "c.wwwweb.top（不用填结尾斜杠）",
                    onChange = viewModel::onBaseUrl,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Next,
                    ),
                )
                if (state.remoteOverrideBaseUrl != null) {
                    Text(
                        text = "» 已被远程配置覆盖：实际使用 ${state.remoteOverrideBaseUrl}，" +
                            "这里填的地址当前不生效",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "ALLOW_HTTP（允许明文 http）",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    CapsuleSwitch(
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
                    label = "API_KEY（解析服务密钥）",
                    value = state.apiKey,
                    placeholder = "没配密钥可留空",
                    onChange = viewModel::onApiKey,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Next,
                    ),
                    isPassword = true,
                )
                if (state.remoteOverrideApiKey) {
                    Text(
                        text = "» 已被远程配置覆盖：实际使用远程下发的 API_KEY，" +
                            "这里填的密钥当前不生效",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                Text(
                    text = "» 当前平台「${state.platform}」：${state.platformNote}",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TechField(
                    label = "KEY_HEADER（仅 LX-Source 网关用）",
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "KEY_IN_QUERY",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    CapsuleSwitch(checked = state.keyInQuery, onCheckedChange = viewModel::onKeyInQuery)
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = viewModel::save,
                        enabled = !state.testingConnection,
                    ) { Text("应用") }
                    TextButton(
                        onClick = viewModel::testConnection,
                        enabled = !state.testingConnection,
                    ) {
                        if (state.testingConnection) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("自检中…")
                        } else {
                            Text("三层自检")
                        }
                    }
                    TextButton(
                        onClick = viewModel::resetApi,
                        enabled = !state.testingConnection,
                    ) { Text("恢复默认") }
                }
                InlineMessage(state, SettingsMessageAnchor.API)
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
                    Button(
                        onClick = viewModel::refreshRemoteConfig,
                        enabled = !state.refreshingRemote,
                    ) {
                        if (state.refreshingRemote) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("检查中…")
                        } else {
                            Text("检查更新")
                        }
                    }
                }
                InfoRow("配置版本", "v${state.remoteVersion}")
                InfoRow("上次检查", state.remoteChecked)
                Text(
                    text = state.remoteUrl,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                )
                InlineMessage(state, SettingsMessageAnchor.REMOTE)
                state.remoteNote?.takeIf { it.isNotBlank() }?.let { note ->
                    Text(
                        text = "» $note",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        // ------------------------------------------------------------ 关于
        SettingsGroupTitle("关于")
        GlassSurface(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InfoRow("当前音源平台", state.platform)
                InfoRow("API 来源", if (state.customized) "自定义（设置页）" else "打包默认")
                InfoRow("已收藏", "${state.favorites} 首")
                InfoRow("C/C++ 引擎", state.native)

                val context = androidx.compose.ui.platform.LocalContext.current
                TextButton(
                    onClick = { viewModel.runDeviceReport(context) },
                    enabled = !state.runningReport,
                ) {
                    if (state.runningReport) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("自检中…")
                    } else {
                        Text("真机自检 → 导出报告到下载目录")
                    }
                }
                InlineMessage(state, SettingsMessageAnchor.REPORT)
                Text(
                    text = "会检查 so 加载 / FFT / 抽头 / 味精 / EQ / 系统采样率，" +
                        "结果写到 Download/yieyu-report-*.txt。没有 adb 时这就是体检单。",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }


        Spacer(Modifier.height(24.dp))
    }

    if (showClearCacheConfirm) {
        AlertDialog(
            onDismissRequest = { showClearCacheConfirm = false },
            title = { Text("清理缓存？") },
            text = {
                Text(
                    "将清理播放链接缓存、封面/图片缓存、其他缓存与搜索历史。" +
                        "下载文件不会被删除，正在播放的封面会保留。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showClearCacheConfirm = false
                    viewModel.clearCache()
                }) { Text("清理") }
            },
            dismissButton = {
                TextButton(onClick = { showClearCacheConfirm = false }) { Text("取消") }
            },
        )
    }

    if (showDeleteDownloadsConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteDownloadsConfirm = false },
            title = { Text("删除已完成下载？") },
            text = {
                Text(
                    "将删除 ${state.cacheUsage?.finishedDownloadCount ?: 0} 个已完成下载的文件" +
                        "并移除对应任务，删了找不回来。" +
                        "排队、下载中、暂停与失败的任务文件不会动。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteDownloadsConfirm = false
                    viewModel.deleteFinishedDownloads()
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDownloadsConfirm = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun TechField(
    label: String,
    value: String,
    placeholder: String,
    onChange: (String) -> Unit,
    keyboardOptions: KeyboardOptions = KeyboardOptions(
        capitalization = KeyboardCapitalization.None,
        autoCorrectEnabled = false,
    ),
    /** 密码字段：默认遮蔽，尾部眼睛切换可见 */
    isPassword: Boolean = false,
) {
    var passwordVisible by rememberSaveable { mutableStateOf(false) }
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
            keyboardOptions = keyboardOptions,
            visualTransformation = if (isPassword && !passwordVisible) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            trailingIcon = if (isPassword) {
                {
                    IconButton(onClick = { passwordVisible = !passwordVisible }) {
                        Icon(
                            imageVector = if (passwordVisible) {
                                Icons.Default.VisibilityOff
                            } else {
                                Icons.Default.Visibility
                            },
                            contentDescription = if (passwordVisible) "隐藏密钥" else "显示密钥",
                        )
                    }
                }
            } else {
                null
            },
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f),
                unfocusedContainerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.45f),
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 就近反馈：只在锚点对应的卡片里显示当前消息 */
@Composable
private fun InlineMessage(state: SettingsUiState, anchor: SettingsMessageAnchor) {
    val message = state.message?.takeIf { state.messageAnchor == anchor } ?: return
    Text(
        text = "» $message",
        fontFamily = FontFamily.Monospace,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.primary,
    )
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
        CapsuleSwitch(checked = checked, onCheckedChange = onChange)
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

/** 设置分组标题：账号 / 外观 / 播放 / 音效 / 下载 / 解析服务 / 关于 */
@Composable
private fun SettingsGroupTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier.padding(top = 20.dp, bottom = 8.dp),
    )
}

/** 字节数人话格式：B / KB / MB / GB，保留一位小数 */
private fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = "B"
    for (next in units) {
        if (value < 1024.0) break
        value /= 1024.0
        unit = next
    }
    return String.format(java.util.Locale.US, "%.1f %s", value, unit)
}
