package com.yieyu.music

import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.SelfImprovement
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.ui.CapsuleSwitch
import com.yieyu.core.ui.GlassSurface
import com.yieyu.core.ui.tr
import com.yieyu.core.ui.rememberRetainedLazyListState
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.delay
import com.yieyu.core.ui.HighlightContainer
import com.yieyu.core.ui.YieYuLayout
import com.yieyu.core.ui.YieYuShapes

/** 设置页：大标题 + 搜索 + 分组条目列表，点条目进内部子页。结构：大圆角白 sheet 卡片分组叠自定义背景，
 * 图标 + 标题 + 副标题 + 右箭头。 */
enum class SettingsPage(val title: String, val titleEn: String) {
    GENERAL("通用设置", "General"),
    THEME("主题与背景", "Theme & background"),
    INTERFACE("界面与交互", "Interface & gestures"),
    PLAYBACK("播放设置", "Playback"),
    LISTEN_TOGETHER("一起听歌", "Listen together"),
    USB_DAC_DSD("USB DAC 与 DSD", "USB DAC & DSD"),
    PLAYER("播放器", "Player"),
    LYRIC_APP("APP内歌词", "In-app lyrics"),
    DESKTOP_LYRIC("桌面歌词设置", "Desktop lyrics"),
    NOTIFICATION("通知与系统联动", "Notifications & system"),
    STEM("AI 分轨", "AI stem separation"),
    PRACTICE("练歌", "Practice"),
    HEARING("听力", "Hearing"),
    SPATIAL("空间音频", "Spatial audio"),
    ROOM_IR("房间与空间音效", "Room & spatial audio"),
    GESTURE_SKIP("摇一摇与手势切歌", "Shake & air gestures"),
    FOCUS_STATS("专注与统计", "Focus & stats"),
    ACCOUNTS("平台账号登录", "Platform accounts"),
    RESOLVER("夜雨解析", "Yieyu resolve"),
    LOCAL_MUSIC("本地音乐", "Local music"),
    DOWNLOAD("下载设置", "Downloads"),
    CACHE("缓存设置", "Cache"),
    BACKUP("备份与恢复", "Backup & restore"),
    ADVANCED("高级设置", "Advanced"),
    ABOUT("关于", "About"),
    FORMAL_REPORT("形式化验证报告", "Formal verification report"),
}

private fun groupTitleEn(zh: String): String = when (zh) {
    "通用与个性化" -> "General & personalization"
    "播放与歌词" -> "Playback & lyrics"
    "账号与音源" -> "Accounts & sources"
    "音乐库与存储" -> "Library & storage"
    "工具与应用" -> "Tools & app"
    else -> zh
}

internal data class SettingsEntry(
    val page: SettingsPage,
    val subtitle: String,
    val keywords: String,
    val icon: ImageVector,
    /** 英文副标题；未译条目回退中文副标题 */
    val subtitleEn: String = subtitle,
    /** 直达入口标题覆盖：同一子页多个显眼入口时用，空则用子页标题 */
    val titleOverride: String? = null,
    val titleEnOverride: String? = null,
)

internal data class SettingsGroup(
    val title: String,
    val entries: List<SettingsEntry>,
)

internal val SETTINGS_GROUPS: List<SettingsGroup> = listOf(
    SettingsGroup(
        "通用与个性化",
        listOf(
            SettingsEntry(
                SettingsPage.GENERAL,
                "",
                "语言 中文 震动 haptic 搜索历史 歌曲列表 平台",
                Icons.Filled.Tune,
            ),
            SettingsEntry(
                SettingsPage.THEME,
                "",
                "主题 背景图 导入背景图 导入 动态壁纸 视频壁纸 动图壁纸 清除背景 清除背景图 " +
                    "相册选图 文件选图 强调色 深色文字 模糊 遮罩 玻璃 动态取色 预设",
                Icons.Filled.Palette,
            ),
            SettingsEntry(
                SettingsPage.INTERFACE,
                "",
                "界面 UI 布局 顶栏 底栏 返回手势 导航 摇一摇 隔空挥手 手势切歌 首页问候 昵称 字体 楷体 迷你播放器 重按 Tab 回根",
                Icons.Filled.Dashboard,
            ),
        ),
    ),
    SettingsGroup(
        "播放与歌词",
        listOf(
            SettingsEntry(
                SettingsPage.PLAYBACK,
                "",
                "播放 音质 顺序 循环 随机 音频焦点 打断 无缝 省流量 EQ 音效 空气感 均衡器 混响 响度 自动跳过 静音裁剪 DLNA 投屏 音乐闹钟 闹钟",
                Icons.Filled.PlayCircle,
            ),
            SettingsEntry(
                SettingsPage.LISTEN_TOGETHER,
                "",
                "一起听歌 一起听 房间码 建房间 加入房间 共享队列 同步播放",
                Icons.Filled.Headphones,
            ),
            SettingsEntry(
                SettingsPage.STEM,
                "",
                "AI分轨 分轨 人声 伴奏 分离 stem 插件 模型",
                Icons.Filled.GraphicEq,
            ),
            SettingsEntry(
                SettingsPage.SPATIAL,
                "",
                "空间音频 空间 声场 头部追踪 头追 HRTF 定位",
                Icons.Filled.GraphicEq,
            ),
            SettingsEntry(
                SettingsPage.USB_DAC_DSD,
                "",
                "USB DAC 直通 bit-perfect DoP DSD DSF DFF 独占 采样率 位深",
                Icons.Filled.PlayCircle,
            ),
            SettingsEntry(
                SettingsPage.PLAYER,
                "",
                "播放器 封面 唱片 频谱 进度 迷你播放器 MiniPlayer 迷你歌词 当前歌词行",
                Icons.Filled.Album,
            ),
            SettingsEntry(
                SettingsPage.LYRIC_APP,
                "",
                "歌词 歌词设置 内容与交互 字号排版 当前行位置 当前行高亮 背景高亮 歌词动效 顺序启用 时间偏移 " +
                    "字体 字号 行距 景深模糊 衰减 羽化 波浪 交错 拼音 假名 翻译 罗马音 双击 校准 逐字颜色 已唱 未唱 调色",
                Icons.Filled.Lyrics,
            ),
            SettingsEntry(
                SettingsPage.DESKTOP_LYRIC,
                "",
                "桌面歌词 悬浮窗 锁定 权限 配色",
                Icons.Filled.TextFields,
            ),
            SettingsEntry(
                SettingsPage.NOTIFICATION,
                "",
                "通知 通知栏 车载 蓝牙歌词 Lyricon 音乐上岛 锁屏",
                Icons.Filled.Notifications,
            ),
            SettingsEntry(
                SettingsPage.PRACTICE,
                "",
                "K歌 一键K歌 练歌 伴奏 录音 打分 音高 和弦 现场 演唱会 大字歌词",
                Icons.Filled.Mic,
            ),
            SettingsEntry(
                SettingsPage.HEARING,
                "",
                "听力保护 音量上限 听力测试 个人EQ 纯音 听力",
                Icons.Filled.Hearing,
            ),
            SettingsEntry(
                SettingsPage.ROOM_IR,
                "",
                "房间 校正 扫频 测量 麦克风 IR 脉冲响应 卷积 音乐厅 教堂 导入 动态范围 扩展",
                Icons.Filled.GraphicEq,
            ),
            SettingsEntry(
                SettingsPage.GESTURE_SKIP,
                "",
                "摇一摇 隔空 手势 挥手 摄像头 前摄 相机 权限 切歌 shake gesture camera",
                Icons.Filled.Vibration,
            ),
            SettingsEntry(
                SettingsPage.FOCUS_STATS,
                "",
                "番茄 专注 白噪音 敲击 耳机 入耳 断开 续播 变速 训练 tempo 切歌 成就 徽章 流量 省流量 统计",
                Icons.Filled.SelfImprovement,
            ),
        ),
    ),
    SettingsGroup(
        "账号与音源",
        listOf(
            SettingsEntry(
                SettingsPage.ACCOUNTS,
                "",
                "账号 登录 网易云 QQ 酷狗 酷我 Bilibili 扫码 cookie 退出",
                Icons.Filled.Person,
            ),
            SettingsEntry(
                SettingsPage.RESOLVER,
                "",
                "夜雨解析 解析器 解析通道 内置服务 自定义网关 API URL API_KEY 卡密 网关 自定义音源 自定义源 JS 脚本 导入脚本 导入 优先级",
                Icons.Filled.Extension,
            ),
        ),
    ),
    SettingsGroup(
        "音乐库与存储",
        listOf(
            SettingsEntry(
                SettingsPage.LOCAL_MUSIC,
                "",
                "本地音乐 扫描 目录 文件 导入",
                Icons.Filled.LibraryMusic,
            ),
            SettingsEntry(
                SettingsPage.DOWNLOAD,
                "",
                "下载 路径 目录 音质 命名",
                Icons.Filled.Download,
            ),
            SettingsEntry(
                SettingsPage.CACHE,
                "",
                "缓存 清理 占用 字体 视频壁纸 动态壁纸 背景图 清除背景 清除背景图 清除视频壁纸 崩溃日志 封面缓存 搜索历史",
                Icons.Filled.Storage,
            ),
            SettingsEntry(
                SettingsPage.BACKUP,
                "",
                "备份 恢复 导出 导入 合并 覆盖",
                Icons.Filled.Backup,
            ),
        ),
    ),
    SettingsGroup(
        "工具与应用",
        listOf(
            SettingsEntry(
                SettingsPage.ADVANCED,
                "",
                "高级 网络 文件选择器 明文 http",
                Icons.Filled.AdminPanelSettings,
            ),
            SettingsEntry(
                SettingsPage.ABOUT,
                "",
                "关于 版本 更新 公告 隐私 许可 开源 形式化 验证 报告 TLA Kani CBMC 崩溃 日志 分享",
                Icons.Filled.Info,
            ),
            SettingsEntry(
                SettingsPage.FORMAL_REPORT,
                "",
                "形式化 验证 报告 证明 TLA Kani CBMC 门禁 大纲 离线",
                Icons.Filled.Info,
            ),
        ),
    ),
)

@Composable
fun SettingsRoute(
    /** 深链直达子页（如播放页「歌词显示设置」）；null 进设置列表 */
    initialPage: SettingsPage? = null,
    /** 重按设置 Tab 回列表信号：值变化即回设置列表（子页是内部状态，弹栈弹不到） */
    resetToListTick: Int = 0,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    // 进页面刷新只读字段（平台/收藏数/远程配置/缓存占用），不抹未保存的输入
    LaunchedEffect(viewModel) { viewModel.refresh() }

    // 消息显示 4 秒后自动消失；以序号为键，同文案连发也能重置计时；
    // 进行中的提示（连接测试/拉取）不自动消失，等结果消息替换
    LaunchedEffect(state.messageSeq) {
        state.message?.takeIf { state.messageAutoDismiss }?.let { _ ->
            delay(4_000)
            viewModel.consumeMessage(state.messageSeq)
        }
    }

    var pageName by rememberSaveable(initialPage) {
        mutableStateOf(initialPage?.name)
    }
    LaunchedEffect(resetToListTick) {
        (resetToListTick > 0).takeIf { it }?.let { _ -> pageName = null }
    }
    val page = SettingsPage.entries.firstOrNull { it.name == pageName }
    var query by rememberSaveable { mutableStateOf("") }
    var showClearCacheConfirm by rememberSaveable { mutableStateOf(false) }
    var showDeleteDownloadsConfirm by rememberSaveable { mutableStateOf(false) }

    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    // 返回层级由设置决定：先回列表（默认）或直接退出设置页（系统返回接管）
    BackHandler(enabled = page != null && appPrefs.settingsBackToList) {
        pageName = null
    }

    page?.let { current ->
        SettingsSubPageScaffold(
            title = tr(current.title, current.titleEn),
            onBack = { pageName = null },
        ) {
            SettingsPageContent(
                page = current,
                state = state,
                viewModel = viewModel,
                onNavigate = { pageName = it.name },
                onClearCacheRequest = { showClearCacheConfirm = true },
                onDeleteDownloadsRequest = { showDeleteDownloadsConfirm = true },
            )
        }
    } ?: SettingsList(
        query = query,
        onQueryChange = { query = it },
        message = state.message?.takeIf { state.messageAnchor == null },
        onOpen = { pageName = it.name },
    )

    showClearCacheConfirm.takeIf { it }?.let { _ ->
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

    showDeleteDownloadsConfirm.takeIf { it }?.let { _ ->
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

/** 设置圆角卡片分组（全设置统一）：真毛玻璃面（采样背景模糊 +半透明底 + 细描边），
 * 不要不透明白框——背景透出来才有层次。列表分组与子页内容共用一处，页面不各自写底色圆角。 */
@Composable
internal fun SettingsCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    GlassSurface(
        modifier = modifier.fillMaxWidth(),
        shape = YieYuShapes.card,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = YieYuLayout.spaceSm, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(YieYuLayout.spaceXs),
        ) { content() }
    }
}

@Composable
private fun SettingsList(
    query: String,
    onQueryChange: (String) -> Unit,
    message: String?,
    onOpen: (SettingsPage) -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    val keyword = query.trim()
    val filteredGroups = keyword.takeIf { it.isNotEmpty() }?.let {
        SETTINGS_GROUPS.mapNotNull { group ->
            group.entries.filter { entry ->
                entry.page.title.contains(keyword, ignoreCase = true) ||
                    entry.titleOverride?.contains(keyword, ignoreCase = true) == true ||
                    entry.subtitle.contains(keyword, ignoreCase = true) ||
                    entry.keywords.contains(keyword, ignoreCase = true) ||
                    group.title.contains(keyword, ignoreCase = true)
            }.takeIf { entries -> entries.isNotEmpty() }
                ?.let { entries -> group.copy(entries = entries) }
        }
    } ?: SETTINGS_GROUPS

    LazyColumn(
        state = rememberRetainedLazyListState(
            "settings:list",
            itemCount = filteredGroups.sumOf { it.entries.size + 1 } + 2,
        ),
        modifier = Modifier.fillMaxSize().imePadding(),
        // 底部留白避让悬浮底栏 + 迷你播放器，最后一项不被遮住
        contentPadding = PaddingValues(start = YieYuLayout.pagePadding, end = YieYuLayout.pagePadding, top = 8.dp, bottom = 160.dp),
    ) {
        item {
            Text(
                text = tr("设置", "Settings"),
                style = MaterialTheme.typography.displayMedium,
                fontWeight = FontWeight.Medium,
                color = tokens.onBackground,
                modifier = Modifier.padding(top = YieYuLayout.spaceMd, bottom = YieYuLayout.spaceMd),
            )
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                placeholder = {
                    Text("输入设置名称或关键词", color = tokens.onBackgroundVariant)
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        tint = tokens.onBackground,
                    )
                },
                trailingIcon = {
                    query.isNotEmpty().takeIf { it }?.let {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "清空搜索",
                            tint = tokens.onBackgroundVariant,
                        )
                    }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                shape = YieYuShapes.pill,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = tokens.onBackground,
                    unfocusedTextColor = tokens.onBackground,
                    focusedContainerColor = tokens.glassTint.copy(alpha = 0.28f),
                    unfocusedContainerColor = tokens.glassTint.copy(alpha = 0.18f),
                    focusedBorderColor = tokens.accent,
                    unfocusedBorderColor = tokens.glassBorder,
                    cursorColor = tokens.accent,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            message?.let { msg ->
                Spacer(Modifier.height(12.dp))
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.accent,
                )
            }
        }

        filteredGroups.isEmpty().takeIf { it }?.let { _ ->
            item {
                Text(
                    text = "没有找到「$keyword」相关的设置，换个关键词试试",
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.onBackgroundVariant,
                    modifier = Modifier.padding(top = 36.dp),
                )
            }
        }

        filteredGroups.forEach { group ->
            item(key = "group-${group.title}") {
                Text(
                    text = tr(group.title, groupTitleEn(group.title)),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    color = tokens.accent,
                    modifier = Modifier.padding(top = YieYuLayout.spaceLg, bottom = 4.dp),
                )
            }
            item(key = "card-${group.title}") {
                SettingsCard {
                    group.entries.forEach { entry ->
                        HighlightContainer(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { onOpen(entry.page) },
                        ) { active ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    // 行高硬下限：拇指热区不被比例压缩
                                    .heightIn(min = YieYuLayout.rowMinHeight)
                                    .padding(horizontal = 10.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = entry.icon,
                                    contentDescription = null,
                                    tint = tokens.onBackground,
                                    modifier = Modifier.size(26.dp),
                                )
                                Column(
                                    modifier = Modifier.weight(1f).padding(start = 16.dp, end = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = tr(entry.titleOverride ?: entry.page.title, entry.titleEnOverride ?: entry.page.titleEn),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = tokens.onBackground,
                                    )
                                    entry.subtitle.takeIf { it.isNotEmpty() }?.let { subtitle ->
                                        Text(
                                            text = tr(subtitle, entry.subtitleEn),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = when (active) {
                                                true -> tokens.onBackground
                                                false -> tokens.onBackgroundVariant
                                            },
                                        )
                                    }
                                }
                                Icon(
                                    imageVector = Icons.Filled.ChevronRight,
                                    contentDescription = null,
                                    tint = when (active) {
                                        true -> tokens.accent
                                        false -> tokens.onBackgroundVariant
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSubPageScaffold(
    title: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Column(modifier = Modifier.fillMaxSize().imePadding()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 8.dp, top = 12.dp, end = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回设置列表",
                    tint = tokens.onBackground,
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Medium,
                color = tokens.onBackground,
            )
        }
        LazyColumn(
            state = rememberRetainedLazyListState("settings:sub:$title", itemCount = 1),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = YieYuLayout.pagePadding,
                end = YieYuLayout.pagePadding,
                top = 12.dp,
                bottom = 160.dp,
            ),
        ) {
            item {
                SettingsCard { content() }
            }
        }
    }
}

// 子页共用小组件（SettingsSubPages.kt 用）

/** 空标题段不渲染：标题空白时整段标题行不出，不留一截空距 */
internal fun settingsSectionTitleVisible(text: String): Boolean = text.isNotBlank()

@Composable
internal fun SettingsSectionTitle(text: String) {
    val tokens = LocalYieYuTokens.current
    settingsSectionTitleVisible(text).takeUnless { it }?.let { _ -> return }
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Medium,
        color = tokens.onBackground,
        modifier = Modifier.padding(top = YieYuLayout.spaceSm),
    )
}

@Composable
internal fun SettingsNote(text: String) {
    val tokens = LocalYieYuTokens.current
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = tokens.onBackgroundVariant,
    )
}

@Composable
internal fun SettingsInfoRow(label: String, value: String) {
    val tokens = LocalYieYuTokens.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = tokens.onBackgroundVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = tokens.onBackground,
        )
    }
}

@Composable
internal fun SettingsToggleRow(
    title: String,
    hint: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = tokens.onBackground)
            Text(
                text = hint,
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onBackgroundVariant,
            )
        }
        CapsuleSwitch(checked = checked, onCheckedChange = onChange, contentDescription = title)
    }
}

/** 未接入条目：如实标注 + 原因，不做假开关 */
@Composable
internal fun SettingsUnavailableRow(title: String, reason: String) {
    val tokens = LocalYieYuTokens.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.onBackground,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "未接入",
                style = MaterialTheme.typography.labelSmall,
                color = tokens.accent,
            )
        }
        Text(
            text = reason,
            style = MaterialTheme.typography.labelSmall,
            color = tokens.onBackgroundVariant,
        )
    }
}

/** 就近反馈：只在锚点对应的子页里显示当前消息 */
@Composable
internal fun SettingsInlineMessage(state: SettingsUiState, anchor: SettingsMessageAnchor) {
    val tokens = LocalYieYuTokens.current
    val message = state.message?.takeIf { state.messageAnchor == anchor } ?: return
    Text(
        text = message,
        style = MaterialTheme.typography.bodyMedium,
        color = tokens.accent,
    )
}

@Composable
internal fun SettingsTechField(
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
    val tokens = LocalYieYuTokens.current
    // 故意不用 rememberSaveable：显隐状态不许跨页面/进程恢复，每次进入都回到默认打码，
    // 避免密钥明文残留在截图/录屏里。以 label 为键隔离各密码框，互不串状态。
    var passwordVisible by remember(label) { mutableStateOf(false) }
    Column {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall,
            color = tokens.onBackgroundVariant,
        )
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            placeholder = {
                Text(
                    placeholder,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onBackgroundVariant,
                )
            },
            textStyle = MaterialTheme.typography.bodyMedium.copy(
                fontFamily = FontFamily.Monospace,
                color = tokens.onBackground,
            ),
            keyboardOptions = keyboardOptions,
            visualTransformation = PasswordVisualTransformation()
                .takeIf { isPassword && !passwordVisible }
                ?: VisualTransformation.None,
            trailingIcon = {
                isPassword.takeIf { it }?.let {
                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                    Icon(
                        imageVector = Icons.Filled.VisibilityOff
                            .takeIf { passwordVisible }
                            ?: Icons.Filled.Visibility,
                            contentDescription = "隐藏密钥".takeIf { passwordVisible } ?: "显示密钥",
                        tint = tokens.onBackgroundVariant,
                    )
                }
                }
            },
            shape = YieYuShapes.card,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = tokens.glassTint.copy(alpha = 0.28f),
                unfocusedContainerColor = tokens.glassTint.copy(alpha = 0.18f),
                focusedBorderColor = tokens.accent,
                unfocusedBorderColor = tokens.glassBorder,
                cursorColor = tokens.accent,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 字节数人话格式：B / KB / MB / GB，保留一位小数 */
internal fun formatSettingsBytes(bytes: Long): String {
    (bytes < 1024L).takeIf { it }?.let { _ -> return "$bytes B" }
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = "B"
    units.takeWhile { value >= 1024.0 }.forEach { next ->
        value /= 1024.0
        unit = next
    }
    return String.format(java.util.Locale.US, "%.1f %s", value, unit)
}

/**
 * 设置页错误文案唯一收口：Toast/就近消息只给人话（发生了什么 + 下一步），
 * 技术原文（异常消息/类名/堆栈）只进 logcat 供排查，绝不拼给用户看。
 * runCatching 护住 Log：单测环境没有 logcat，不能让记日志把错误处理本身打崩。
 */
internal fun settingsErrorMessage(
    humanMessage: String,
    error: Throwable? = null,
    detail: String? = null,
): String {
    runCatching {
        Log.w(
            "YieyuSettings",
            listOfNotNull(humanMessage, detail?.takeIf { it.isNotBlank() })
                .joinToString(" | "),
            error,
        )
    }
    return humanMessage
}
