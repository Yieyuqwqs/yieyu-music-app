package com.yieyu.music

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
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
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.BackupImportStrategy
import com.yieyu.core.domain.repository.BackupPreview
import com.yieyu.core.domain.repository.BackupRepository
import com.yieyu.core.domain.repository.CarLyricMode
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.player.PlayMode
import com.yieyu.core.ui.CapsuleSegmented
import com.yieyu.core.ui.CapsuleSwitch
import com.yieyu.core.ui.LocalYieYuTokens
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yieyu.core.ui.highlightClickable

/**
 * 设置子页内容：每个子页只放该主题的项，项多时子页内再按小节分组
 * （如播放设置 → 音质与顺序 / 播放行为 / 声音打断 / 音效 / 省流量），
 * 不把所有开关堆成一个长页。透明底，文字走主题令牌。
 * 没有的功能如实标注「未接入」+ 原因，不做假开关。
 */
@Composable
internal fun SettingsPageContent(
    page: SettingsPage,
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onNavigate: (SettingsPage) -> Unit,
    onClearCacheRequest: () -> Unit,
    onDeleteDownloadsRequest: () -> Unit,
) {
    when (page) {
        SettingsPage.GENERAL -> GeneralPage(state, onNavigate)
        SettingsPage.THEME -> ThemePage()
        SettingsPage.INTERFACE -> InterfacePage(onNavigate)
        SettingsPage.PLAYBACK -> PlaybackPage(state, viewModel)
        SettingsPage.PLAYER -> PlayerPage()
        SettingsPage.LYRIC_APP -> LyricAppPage(onNavigate)
        SettingsPage.DESKTOP_LYRIC -> DesktopLyricSettingsSection()
        SettingsPage.NOTIFICATION -> NotificationPage(state, viewModel, onNavigate)
        SettingsPage.ACCOUNTS -> AccountsPage(state)
        SettingsPage.RESOLVER -> ResolverPage(state, viewModel)
        SettingsPage.LOCAL_MUSIC -> LocalMusicPage(onNavigate)
        SettingsPage.DOWNLOAD -> DownloadPage(state, viewModel)
        SettingsPage.CACHE -> CachePage(state, viewModel, onClearCacheRequest, onDeleteDownloadsRequest)
        SettingsPage.BACKUP -> BackupSettingsPage(viewModel)
        SettingsPage.TOOLBOX -> ToolboxPage(state, viewModel, onNavigate)
        SettingsPage.ADVANCED -> AdvancedPage(state, viewModel, onNavigate)
        SettingsPage.ABOUT -> AboutPage(state, onNavigate)
    }
}

// ---------------------------------------------------------------- 通用与个性化

@Composable
private fun GeneralPage(state: SettingsUiState, onNavigate: (SettingsPage) -> Unit) {
    val context = LocalContext.current
    // 震动开关：app_prefs / haptics_enabled（默认 true），根布局按此门控 LocalHapticFeedback
    val prefs = remember(context) {
        context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
    }
    var hapticsEnabled by rememberSaveable {
        mutableStateOf(prefs.getBoolean("haptics_enabled", true))
    }

    SettingsSectionTitle("语言")
    SettingsUnavailableRow(
        title = "界面语言",
        reason = "当前只有简体中文，未接入多语言切换。",
    )

    SettingsSectionTitle("反馈")
    SettingsToggleRow(
        title = "震动反馈",
        hint = "点按、切换等操作时的触感反馈；关掉后全 App 不再震动",
        checked = hapticsEnabled,
        onChange = { value ->
            hapticsEnabled = value
            prefs.edit().putBoolean("haptics_enabled", value).apply()
        },
    )

    SettingsSectionTitle("歌曲列表与搜索习惯")
    SettingsInfoRow("当前音源平台", state.platform)
    SettingsNote("当前平台「${state.platform}」：${state.platformNote}")
    SettingsNote("搜索平台在搜索页切换；搜索历史随「缓存设置 → 清理缓存」一并清除。")
    TextButton(onClick = { onNavigate(SettingsPage.CACHE) }) { Text("去缓存设置") }
}

@Composable
private fun ThemePage() {
    SettingsSectionTitle("背景图与自定义颜色")
    AppearanceSettingsSection(part = AppearancePart.THEME)

    SettingsSectionTitle("主题模式与动态取色")
    SettingsUnavailableRow(
        title = "跟随系统 / 预设主题",
        reason = "按你的要求不做：只有一套完全自定义的主题，深浅靠上面的「深色文字」" +
            "与遮罩调节，不跟随系统、没有预设主题可选。",
    )
    SettingsUnavailableRow(
        title = "动态取色（系统壁纸取色）",
        reason = "未接入系统动态取色；强调色可从背景图主色自动生成（见上方），也可手动选色。",
    )
}

@Composable
private fun InterfacePage(onNavigate: (SettingsPage) -> Unit) {
    SettingsSectionTitle("字体")
    FontSettingsSection()

    SettingsSectionTitle("布局")
    SettingsUnavailableRow(
        title = "UI 风格 / 屏幕布局",
        reason = "未接入多套 UI 风格与布局切换，当前为固定布局；" +
            "外观差异靠主题与背景（背景图、玻璃、强调色、深浅文字）调节。",
    )
    TextButton(onClick = { onNavigate(SettingsPage.THEME) }) { Text("去主题与背景调节") }

    SettingsSectionTitle("顶栏、底栏与返回手势")
    SettingsUnavailableRow(
        title = "顶栏 / 底栏样式",
        reason = "未接入顶栏底栏样式切换；底栏与迷你播放器为悬浮半透明样式，随主题玻璃参数变化。",
    )
    SettingsUnavailableRow(
        title = "返回手势",
        reason = "未接入自定义返回手势，跟随系统返回（手势/按键）；设置子页内返回先回设置列表。",
    )
}

// ---------------------------------------------------------------- 播放与歌词

@Composable
private fun PlaybackPage(state: SettingsUiState, viewModel: SettingsViewModel) {
    val tokens = LocalYieYuTokens.current
    SettingsNote("改完立刻生效，不用点应用")

    SettingsSectionTitle("音质与顺序")
    Text("播放音质", style = MaterialTheme.typography.bodyMedium, color = tokens.onBackground)
    SettingsNote("与下载音质独立；切换后当前曲按新档位重新取链，服务端实际档位以播放页显示为准")
    CapsuleSegmented(
        options = AudioQuality.entries.map { it.label },
        selectedIndex = AudioQuality.entries.indexOf(state.playbackQuality),
        onSelect = { viewModel.onPlaybackQuality(AudioQuality.entries[it]) },
    )
    Text("播放顺序", style = MaterialTheme.typography.bodyMedium, color = tokens.onBackground)
    CapsuleSegmented(
        options = listOf("列表循环", "单曲循环", "随机播放"),
        selectedIndex = state.playMode.ordinal,
        onSelect = { viewModel.onPlayMode(PlayMode.entries[it]) },
    )

    SettingsSectionTitle("播放行为")
    SettingsToggleRow(
        title = "播放失败自动跳过",
        hint = "彻底取不到链的歌自动跳下一首（单曲循环 / 队列只有一首时不跳）",
        checked = state.autoSkipOnError,
        onChange = viewModel::onAutoSkipOnError,
    )
    SettingsToggleRow(
        title = "启动后自动播放",
        hint = "冷启动接着播上次那首（默认只恢复队列，不自动出声）",
        checked = state.autoPlayOnStart,
        onChange = viewModel::onAutoPlayOnStart,
    )
    SettingsToggleRow(
        title = "无缝播放",
        hint = "提前解析下一首直链并预缓冲，切歌不停顿（倍速/变调/淡化在播放页调音面板）",
        checked = state.gaplessEnabled,
        onChange = viewModel::onGaplessEnabled,
    )

    SettingsSectionTitle("声音打断")
    SettingsToggleRow(
        title = "其他应用播放时暂停",
        hint = "关掉 = 共同播放，不抢音频焦点（和别的 App 一起响）",
        checked = state.shareAudioFocus,
        onChange = viewModel::onShareAudioFocus,
    )

    SettingsSectionTitle("音效（EQ / 混响 / 环绕）")
    SettingsNote(
        "EQ、混响、环绕、Vinyl、Hi-Res 在播放页调音面板调，参数已持久化，" +
            "重启 App 自动恢复（HRTF 除外，见下）。这里只显示当前状态，不重复放一套开关。",
    )
    SettingsInfoRow("当前音效", state.effectSummary)
    SettingsInfoRow("主增益", "${state.masterGainPercent}%")
    if (state.hrtfPendingRestore) {
        SettingsNote(
            "HRTF 上次关 App 时开着，重启后没有自动恢复" +
                "（传感器与耳机状态每次不同），需要的话在播放页调音面板手动打开",
        )
    }
    SettingsToggleRow(
        title = "响度均衡",
        hint = "按每首歌实际电平慢速拉平音量，目标响度在播放页调音面板调",
        checked = state.loudnessEnabled,
        onChange = viewModel::onLoudnessEnabled,
    )
    SettingsInlineMessage(state, SettingsMessageAnchor.EFFECTS)

    SettingsSectionTitle("省流量")
    SettingsToggleRow(
        title = "省流量模式",
        hint = "计费网络（移动数据/计费热点）上自动把播放音质封顶到下面档位，" +
            "回 WiFi 自动恢复你选的档位；不打断正在播的这首，下一首生效",
        checked = state.dataSaverEnabled,
        onChange = viewModel::onDataSaverEnabled,
    )
    if (state.dataSaverEnabled) {
        Text("计费网络音质上限", style = MaterialTheme.typography.bodyMedium, color = tokens.onBackground)
        CapsuleSegmented(
            options = AudioQuality.entries.map { it.label },
            selectedIndex = AudioQuality.entries.indexOf(state.dataSaverQuality),
            onSelect = { viewModel.onDataSaverQuality(AudioQuality.entries[it]) },
        )
    }
    SettingsInfoRow(
        "当前网络",
        when {
            state.dataSaverActive ->
                "计费网络 · 省流量封顶中（上限 ${state.dataSaverQuality.label}）"
            state.meteredNetwork -> "计费网络"
            else -> "非计费网络（WiFi 等）"
        },
    )
    SettingsInlineMessage(state, SettingsMessageAnchor.PLAYBACK)
}

@Composable
private fun PlayerPage() {
    SettingsSectionTitle("封面与频谱")
    AppearanceSettingsSection(part = AppearancePart.PLAYER)

    SettingsSectionTitle("歌曲信息、进度与迷你播放器")
    SettingsUnavailableRow(
        title = "歌曲信息 / 进度条样式",
        reason = "未接入独立样式设置，播放页固定展示歌名、歌手、进度与歌词窗。",
    )
    SettingsUnavailableRow(
        title = "迷你播放器",
        reason = "未接入迷你播放器样式/开关设置；有播放队列时悬浮显示，点按进播放页。",
    )
}

@Composable
private fun LyricAppPage(onNavigate: (SettingsPage) -> Unit) {
    SettingsSectionTitle("排版（字体 / 字号 / 行距）")
    LyricAppearanceSettingsSection()

    SettingsSectionTitle("动效与景深模糊")
    AppearanceSettingsSection(part = AppearancePart.LYRIC_ANIMATION)

    SettingsSectionTitle("桌面歌词")
    SettingsNote("桌面悬浮歌词的字号、配色与锁定在「桌面歌词设置」里单独调。")
    TextButton(onClick = { onNavigate(SettingsPage.DESKTOP_LYRIC) }) {
        Text("去桌面歌词设置")
    }
}

@Composable
private fun NotificationPage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onNavigate: (SettingsPage) -> Unit,
) {
    SettingsSectionTitle("通知栏")
    SettingsNote(
        "通知栏提供播放控制与当前歌曲信息，样式随系统媒体通知走，未接入自定义操作按钮配置。",
    )

    SettingsSectionTitle("蓝牙 / 车载歌词推送")
    SettingsNote(
        "把当前歌词行写进蓝牙/车机会话信息。车机和耳机没有歌词栏，只能借标题/副标题栏；" +
            "到底显不显示、显示哪一栏取决于车机/耳机的协议与固件，" +
            "本机只能保证写进去且不刷爆蓝牙。通知栏不受影响，仍显示歌名与歌手",
    )
    CapsuleSegmented(
        options = CarLyricMode.entries.map { it.label },
        selectedIndex = CarLyricMode.entries.indexOf(state.carLyricMode),
        onSelect = { viewModel.onCarLyricMode(CarLyricMode.entries[it]) },
    )

    SettingsSectionTitle("系统联动")
    SettingsUnavailableRow(
        title = "Lyricon",
        reason = "未接入 Lyricon 歌词推送接口。",
    )
    SettingsUnavailableRow(
        title = "音乐上岛",
        reason = "未接入灵动岛/音乐上岛接口（依赖特定系统与模块）。",
    )
    TextButton(onClick = { onNavigate(SettingsPage.DESKTOP_LYRIC) }) {
        Text("桌面悬浮歌词去「桌面歌词设置」")
    }
}

// ---------------------------------------------------------------- 账号与音源

@Composable
private fun AccountsPage(state: SettingsUiState) {
    SettingsSectionTitle("当前状态")
    SettingsInfoRow("当前音源平台", state.platform)
    SettingsNote(
        "默认匿名模式：搜索与播放不登录平台账号。" +
            "登录解锁 QQ 全量搜索与网易云个人歌单。",
    )
    SettingsNote("当前平台「${state.platform}」：${state.platformNote}")

    SettingsSectionTitle("平台登录与凭据管理")
    PlatformAccountsSection()
}

@Composable
private fun ResolverPage(state: SettingsUiState, viewModel: SettingsViewModel) {
    val tokens = LocalYieYuTokens.current

    SettingsSectionTitle("解析服务")
    SettingsTechField(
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
        SettingsNote(
            "已被远程配置覆盖：实际使用 ${state.remoteOverrideBaseUrl}，这里填的地址当前不生效",
        )
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "ALLOW_HTTP（允许明文 http）",
            style = MaterialTheme.typography.labelMedium,
            color = tokens.onBackgroundVariant,
            modifier = Modifier.weight(1f),
        )
        CapsuleSwitch(checked = state.allowCleartext, onCheckedChange = viewModel::onAllowCleartext)
    }
    if (!state.allowCleartext) {
        SettingsNote("默认只允许 https：明文直链可能被替换，自建免证书网关才需要打开")
    }
    SettingsTechField(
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
        SettingsNote("已被远程配置覆盖：实际使用远程下发的 API_KEY，这里填的密钥当前不生效")
    }
    SettingsNote("当前平台「${state.platform}」：${state.platformNote}")
    SettingsTechField(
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
            style = MaterialTheme.typography.labelMedium,
            color = tokens.onBackgroundVariant,
            modifier = Modifier.weight(1f),
        )
        CapsuleSwitch(checked = state.keyInQuery, onCheckedChange = viewModel::onKeyInQuery)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = viewModel::save, enabled = !state.testingConnection) { Text("应用") }
        TextButton(onClick = viewModel::testConnection, enabled = !state.testingConnection) {
            if (state.testingConnection) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
                Text("自检中…")
            } else {
                Text("三层自检")
            }
        }
        TextButton(onClick = viewModel::resetApi, enabled = !state.testingConnection) {
            Text("恢复默认")
        }
    }
    SettingsInlineMessage(state, SettingsMessageAnchor.API)

    SettingsSectionTitle("优先级与自定义音源")
    SettingsUnavailableRow(
        title = "多解析服务优先级",
        reason = "未接入多服务队列：当前只有一个解析服务地址，失败时靠播放设置里的自动跳过兜底。",
    )
    SettingsUnavailableRow(
        title = "自定义音源 / JS 音源脚本",
        reason = "未接入，且项目红线禁止引入 JS 引擎执行第三方音源脚本；" +
            "自建网关请填上面的 BASE_URL。",
    )

    SettingsSectionTitle("热更新（远程配置）")
    SettingsNote("只热更配置，不热更代码")
    SettingsInfoRow("配置版本", "v${state.remoteVersion}")
    SettingsInfoRow("上次检查", state.remoteChecked)
    SettingsNote(state.remoteUrl)
    Button(onClick = viewModel::refreshRemoteConfig, enabled = !state.refreshingRemote) {
        if (state.refreshingRemote) {
            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(6.dp))
            Text("检查中…")
        } else {
            Text("检查更新")
        }
    }
    SettingsInlineMessage(state, SettingsMessageAnchor.REMOTE)
    state.remoteNote?.takeIf { it.isNotBlank() }?.let { note ->
        Text(text = note, style = MaterialTheme.typography.bodySmall, color = tokens.accent)
    }
}

// ---------------------------------------------------------------- 音乐库与存储

@Composable
private fun LocalMusicPage(onNavigate: (SettingsPage) -> Unit) {
    SettingsSectionTitle("扫描与过滤")
    SettingsUnavailableRow(
        title = "本地音乐扫描（扫描目录 / 歌曲过滤）",
        reason = "未接入，且项目红线禁止 MediaStore 本地媒体扫描；本 App 只播在线音源与已下载文件。",
    )

    SettingsSectionTitle("本地文件")
    SettingsNote("已下载的歌曲文件在下载页管理，占用与删除在缓存设置里。")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { onNavigate(SettingsPage.DOWNLOAD) }) { Text("下载设置") }
        TextButton(onClick = { onNavigate(SettingsPage.CACHE) }) { Text("缓存设置") }
    }
}

@Composable
private fun DownloadPage(state: SettingsUiState, viewModel: SettingsViewModel) {
    val context = LocalContext.current
    val dirPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val taken = runCatching {
            context.contentResolver.takePersistableUriPermission(uri, flags)
        }.isSuccess
        if (!taken) {
            Toast.makeText(
                context,
                "系统没有授予长期写入权限，重启 App 后可能需要重选目录",
                Toast.LENGTH_LONG,
            ).show()
        }
        viewModel.onDownloadDir(
            uri.toString(),
            uri.lastPathSegment?.substringAfterLast(':') ?: "已选择目录",
        )
    }

    SettingsSectionTitle("下载路径")
    SettingsInfoRow("当前下载目录", state.downloadDirLabel ?: "还没有选择下载目录")
    SettingsNote("走系统目录选择器授权，不需要存储权限；下载页选的也是同一个目录。")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = {
            try {
                dirPicker.launch(null)
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(context, "这台设备没有可用的目录选择器", Toast.LENGTH_LONG).show()
            }
        }) { Text(if (state.downloadDirLabel == null) "选择下载目录" else "更换目录") }
        if (state.downloadDirLabel != null) {
            TextButton(onClick = { viewModel.onDownloadDir(null, null) }) { Text("清除") }
        }
    }

    SettingsSectionTitle("下载音质")
    SettingsNote(
        "与播放音质完全独立：播放切档不影响下载，下载设高档也不费播放流量。" +
            "只影响之后入队的下载；服务端实际给的档位会在下载列表如实显示",
    )
    CapsuleSegmented(
        options = AudioQuality.entries.map { it.label },
        selectedIndex = AudioQuality.entries.indexOf(state.downloadQuality),
        onSelect = { viewModel.onDownloadQuality(AudioQuality.entries[it]) },
    )
    SettingsInlineMessage(state, SettingsMessageAnchor.DOWNLOAD)

    SettingsSectionTitle("文件命名与下载规则")
    SettingsUnavailableRow(
        title = "自定义文件命名模板",
        reason = "未接入命名模板，下载文件按固定规则命名。",
    )
    SettingsUnavailableRow(
        title = "并发数 / 仅 WiFi 下载等规则",
        reason = "未接入下载并发与网络规则设置；任务的暂停、继续、重试在下载页操作。",
    )
}

@Composable
private fun CachePage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onClearCacheRequest: () -> Unit,
    onDeleteDownloadsRequest: () -> Unit,
) {
    SettingsSectionTitle("缓存占用")
    val usage = state.cacheUsage
    if (usage == null) {
        SettingsNote("正在统计…")
    } else {
        SettingsInfoRow("播放缓存", "${formatSettingsBytes(usage.playbackBytes)}（流式播放无磁盘缓存）")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "播放链接缓存",
                    style = MaterialTheme.typography.bodyMedium,
                    color = LocalYieYuTokens.current.onBackground,
                )
                SettingsNote(
                    "内存中现有 ${state.cachedUrls} 条（直链寿命按分钟算，超时自动重新解析）",
                )
            }
            TextButton(onClick = viewModel::clearUrlCache) { Text("清空") }
        }
        SettingsInlineMessage(state, SettingsMessageAnchor.URL_CACHE)
        SettingsInfoRow("封面缓存", formatSettingsBytes(usage.coverBytes))
        SettingsInfoRow(
            "下载文件",
            "${formatSettingsBytes(usage.downloadBytes)} · ${usage.downloadFileCount} 个文件",
        )
        SettingsInfoRow("其他缓存", formatSettingsBytes(usage.otherBytes))
        SettingsInfoRow("可清理缓存合计", formatSettingsBytes(usage.totalCacheBytes))
        if (usage.activeDownloadCount > 0) {
            SettingsNote("${usage.activeDownloadCount} 个下载排队/进行中/暂停中，清理不会碰它们的文件")
        }
    }

    SettingsSectionTitle("缓存清理")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = onClearCacheRequest,
            enabled = !state.clearingCache,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.tertiary,
            ),
        ) {
            if (state.clearingCache) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
                Text("清理中…")
            } else {
                Text("清理缓存")
            }
        }
        TextButton(
            onClick = onDeleteDownloadsRequest,
            enabled = !state.deletingDownloads &&
                (state.cacheUsage?.finishedDownloadCount ?: 0) > 0,
        ) {
            if (state.deletingDownloads) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
                Text("删除中…")
            } else {
                Text("删除已完成下载")
            }
        }
    }
    SettingsNote(
        "清理缓存 = 链接缓存 + 封面/图片缓存 + 其他缓存 + 搜索历史，" +
            "不删下载文件；删下载文件单独确认，只删已完成的",
    )
    SettingsInlineMessage(state, SettingsMessageAnchor.CACHE)

    SettingsSectionTitle("缓存上限与网页数据")
    SettingsUnavailableRow(
        title = "缓存上限",
        reason = "未接入上限设置：播放是流式无磁盘缓存，封面/图片缓存由图片库与系统管理，" +
            "占用大了用上面的清理即可。",
    )
    SettingsNote(
        "网页数据：平台登录的 Cookie 加密存在本机，清缓存不会清登录态；" +
            "要清某个平台的登录数据，在「平台账号登录」里退出登录即彻底删除。",
    )
}

@Composable
private fun BackupSettingsPage(viewModel: SettingsViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tokens = LocalYieYuTokens.current
    var preview by remember { mutableStateOf<BackupPreview?>(null) }
    var strategy by rememberSaveable { mutableStateOf(BackupImportStrategy.MERGE.name) }
    var busy by remember { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val text = viewModel.exportBackupText()
                    context.contentResolver.openOutputStream(uri, "wt")?.use { output ->
                        output.write(text.toByteArray(Charsets.UTF_8))
                    } ?: error("打不开这个文件")
                }
            }
            busy = false
            message = if (result.isSuccess) {
                "备份已导出"
            } else {
                "导出失败：${result.exceptionOrNull()?.message}"
            }
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        readBytesCapped(input, BackupRepository.MAX_BACKUP_BYTES)
                    } ?: error("打不开这个文件")
                    viewModel.previewBackup(bytes.toString(Charsets.UTF_8)).getOrThrow()
                }
            }
            busy = false
            result.onSuccess { preview = it }
                .onFailure {
                    message = it.message ?: "导入失败"
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }
        }
    }

    SettingsSectionTitle("导出")
    SettingsNote(
        "把收藏、歌单、最近播放、播放设置、主题参数和均衡预设导出为单个文件；" +
            "文件带格式版本与校验和，损坏会被拒绝。与资料库页的备份是同一份数据。",
    )
    SettingsNote(
        "不会导出：解析服务地址与密钥、cookie/登录态、主题背景图文件、" +
            "下载任务、播放队列、听歌统计。",
    )
    Button(
        onClick = {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.CHINA).format(Date())
            try {
                exportLauncher.launch("yieyu-backup-$stamp.json")
            } catch (e: ActivityNotFoundException) {
                message = "这台设备没有可用的文件选择器，无法导出"
            }
        },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
    ) { Text("导出备份文件") }

    SettingsSectionTitle("恢复")
    SettingsNote("导入时先预览内容，再选合并还是覆盖。")
    OutlinedButton(
        onClick = {
            try {
                importLauncher.launch(arrayOf("*/*"))
            } catch (e: ActivityNotFoundException) {
                message = "这台设备没有可用的文件选择器，无法导入"
            }
        },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
    ) { Text("从备份文件导入") }
    if (busy) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("处理中…", style = MaterialTheme.typography.bodySmall, color = tokens.onBackground)
        }
    }
    message?.let {
        Text(it, style = MaterialTheme.typography.bodyMedium, color = tokens.accent)
    }

    val currentPreview = preview
    if (currentPreview != null) {
        AlertDialog(
            onDismissRequest = {
                preview = null
                viewModel.discardBackup()
            },
            title = { Text("导入备份？") },
            text = {
                Column {
                    Text(
                        buildString {
                            appendLine(
                                "导出于 " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
                                    .format(Date(currentPreview.exportedAtMs)),
                            )
                            appendLine("收藏 ${currentPreview.favoriteCount} 首")
                            appendLine(
                                "歌单 ${currentPreview.playlistCount} 个" +
                                    "（共 ${currentPreview.playlistSongCount} 首）",
                            )
                            appendLine("最近播放 ${currentPreview.recentCount} 条")
                            appendLine("均衡预设 ${currentPreview.eqPresetCount} 组")
                            appendLine("搜索历史 ${currentPreview.searchHistoryCount} 条")
                            append(
                                "主题参数 ${if (currentPreview.hasTheme) "有" else "无"} · " +
                                    "播放设置 ${if (currentPreview.hasPlaybackSettings) "有" else "无"}",
                            )
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(12.dp))
                    BackupStrategyRow(
                        selected = strategy == BackupImportStrategy.MERGE.name,
                        title = "合并（推荐）",
                        subtitle = "收藏/歌单/最近取并集，同名歌单合并曲目；本机设置与主题不变",
                        onClick = { strategy = BackupImportStrategy.MERGE.name },
                    )
                    BackupStrategyRow(
                        selected = strategy == BackupImportStrategy.OVERWRITE.name,
                        title = "覆盖",
                        subtitle = "资料库整体替换为备份内容，设置/主题/预设也一并恢复（背景图保留本机的）",
                        onClick = { strategy = BackupImportStrategy.OVERWRITE.name },
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val chosen = BackupImportStrategy.entries
                        .firstOrNull { it.name == strategy } ?: BackupImportStrategy.MERGE
                    preview = null
                    viewModel.applyBackup(chosen)
                        .onSuccess {
                            message = if (chosen == BackupImportStrategy.MERGE) {
                                "已合并导入备份"
                            } else {
                                "已覆盖恢复备份"
                            }
                            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                        }
                        .onFailure { message = it.message ?: "导入失败" }
                }) { Text("确认导入") }
            },
            dismissButton = {
                TextButton(onClick = {
                    preview = null
                    viewModel.discardBackup()
                }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun BackupStrategyRow(
    selected: Boolean,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().highlightClickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.labelSmall)
        }
    }
}

/** 限长读文件：超过上限直接报错，不把超大文件整份读进内存 */
private fun readBytesCapped(input: java.io.InputStream, maxBytes: Int): ByteArray {
    val buffer = java.io.ByteArrayOutputStream()
    val chunk = ByteArray(64 * 1024)
    var total = 0
    while (true) {
        val read = input.read(chunk)
        if (read < 0) break
        total += read
        require(total <= maxBytes) { BackupRepository.MSG_FILE_TOO_LARGE }
        buffer.write(chunk, 0, read)
    }
    return buffer.toByteArray()
}

// ---------------------------------------------------------------- 工具与应用

@Composable
private fun ToolboxPage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onNavigate: (SettingsPage) -> Unit,
) {
    SettingsSectionTitle("诊断工具")
    DiagnosticActions(state, viewModel)

    SettingsSectionTitle("常用工具入口")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { onNavigate(SettingsPage.BACKUP) }) { Text("备份与恢复") }
        TextButton(onClick = { onNavigate(SettingsPage.CACHE) }) { Text("缓存清理") }
        TextButton(onClick = { onNavigate(SettingsPage.DOWNLOAD) }) { Text("下载设置") }
    }
    SettingsUnavailableRow(
        title = "铃声制作 / 音频格式转换等媒体工具",
        reason = "未接入媒体编辑类工具。",
    )
}

@Composable
private fun AdvancedPage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onNavigate: (SettingsPage) -> Unit,
) {
    SettingsSectionTitle("网络")
    SettingsInfoRow(
        "当前网络",
        if (state.meteredNetwork) "计费网络" else "非计费网络（WiFi 等）",
    )
    SettingsNote("省流量封顶在播放设置；明文 http 放行在第三方解析服务（ALLOW_HTTP）。")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { onNavigate(SettingsPage.PLAYBACK) }) { Text("播放设置") }
        TextButton(onClick = { onNavigate(SettingsPage.RESOLVER) }) { Text("解析服务") }
    }

    SettingsSectionTitle("文件选择器")
    SettingsNote(
        "背景图、下载目录、备份文件都走系统文件/相册选择器授权，" +
            "不需要存储权限；相册选图不可用的机型会自动降级为文件选图。",
    )

    SettingsSectionTitle("日志与诊断")
    SettingsInfoRow("C/C++ 引擎", state.native)
    DiagnosticActions(state, viewModel)
}

@Composable
private fun DiagnosticActions(state: SettingsUiState, viewModel: SettingsViewModel) {
    val context = LocalContext.current
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = { viewModel.runDeviceReport(context) },
            enabled = !state.runningReport,
        ) {
            if (state.runningReport) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
                Text("自检中…")
            } else {
                Text("真机自检 → 导出报告")
            }
        }
        TextButton(onClick = {
            val text = viewModel.diagnosticText()
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Yieyu 播放诊断")
                putExtra(Intent.EXTRA_TEXT, text)
            }
            try {
                context.startActivity(Intent.createChooser(intent, "分享播放诊断"))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(context, "没有可用的分享应用", Toast.LENGTH_LONG).show()
            }
        }) { Text("分享播放诊断") }
    }
    SettingsNote(
        "自检会检查 so 加载 / FFT / 抽头 / 味精 / EQ / 系统采样率与播放探针，" +
            "结果写到 Download/yieyu-report-*.txt。没有 adb 时这就是体检单。",
    )
    SettingsInlineMessage(state, SettingsMessageAnchor.REPORT)
}

@Composable
private fun AboutPage(state: SettingsUiState, onNavigate: (SettingsPage) -> Unit) {
    val context = LocalContext.current
    val version = remember(context) {
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION") info.versionCode.toLong()
            }
            "${info.versionName ?: "未知"}（$code）"
        }.getOrDefault("未知")
    }

    SettingsSectionTitle("应用信息")
    SettingsInfoRow("版本", version)
    SettingsInfoRow("当前音源平台", state.platform)
    SettingsInfoRow("API 来源", if (state.customized) "自定义（设置页）" else "打包默认")
    SettingsInfoRow("已收藏", "${state.favorites} 首")
    SettingsInfoRow("C/C++ 引擎", state.native)

    SettingsSectionTitle("版本更新与公告")
    SettingsUnavailableRow(
        title = "应用内版本更新检查",
        reason = "未接入 APK 更新检查；远程配置只热更配置不热更代码，检查入口在第三方解析服务。",
    )
    TextButton(onClick = { onNavigate(SettingsPage.RESOLVER) }) { Text("去检查远程配置") }
    val note = state.remoteNote?.takeIf { it.isNotBlank() }
    if (note != null) {
        SettingsInfoRow("公告", note)
    } else {
        SettingsUnavailableRow(
            title = "公告",
            reason = "当前没有公告（远程配置下发公告时会显示在这里）。",
        )
    }
}
