package com.yieyu.music

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import android.content.SharedPreferences
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.navArgument
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.yieyu.core.domain.model.AccentMode
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.ThemeSettingsRepository
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.domain.util.PlaybackIntents
import com.yieyu.core.nativebridge.NativeLyricCenterCalculator
import com.yieyu.core.ui.AppBackground
import com.yieyu.core.ui.LocalLyricCenterCalculator
import com.yieyu.core.ui.LocalAppLanguage
import com.yieyu.core.ui.tr
import com.yieyu.core.ui.BackgroundImageStore
import com.yieyu.core.ui.YieYuTheme
import com.yieyu.feature.player.MiniPlayerRoute
import com.yieyu.feature.player.PlayerRoute
import com.yieyu.feature.player.QueueRoute
import com.yieyu.feature.search.SearchRoute
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import javax.inject.Inject
import com.yieyu.core.player.LocalSongReader
import com.yieyu.core.ui.AppPrefs
import com.yieyu.core.ui.BottomBarStyle

/** 路由表 */
sealed class AppRoute(val route: String) {
    data object Search : AppRoute("search")
    data object Library : AppRoute("library")
    data object Download : AppRoute("download")
    data object Settings : AppRoute("settings?page={page}") {
        const val ARG_PAGE = "page"

        /** [page] 为空进设置列表；给子页则直达该子页（播放页歌词设置入口） */
        fun route(page: SettingsPage? = null): String =
            "settings?page=${page?.name.orEmpty()}"
    }
    data object Player : AppRoute("player")
    data object Queue : AppRoute("queue")

    /** 自建歌单详情。路由模板里带参数，实际跳转用 [route] 拼 id——不要直接拿 [route] 去 navigate，
     * 那样会跳到一个 id 字面量为 "{playlistId}" 的页面。 */
    data object Discover : AppRoute("discover")
    data object ListenTogether : AppRoute("listen-together")

    /** 在线歌单 / 榜单详情 */
    data object OnlinePlaylist : AppRoute("online/{onlinePlaylistId}") {
        const val ARG_ID = "onlinePlaylistId"

        // id 可能含 / ? # % 空格，不编码会跳错页或直接抛异常
        fun route(id: String): String = "online/${Uri.encode(id)}"
    }

    /** 专辑详情。带平台和专辑名：非网易云没有目录接口，详情页靠平台+名字降级搜索；
     * 平台不给 albumId（或老数据没有）时 id 传 "-"，只靠名字也能进。 */
    data object Album : AppRoute("album/{platform}/{albumId}?name={name}") {
        const val ARG_PLATFORM = "platform"
        const val ARG_ID = "albumId"
        const val ARG_NAME = "name"

        // id/名字可能含 / ? # % 空格，不编码会跳错页或直接抛异常
        fun route(platform: String, id: String?, name: String?): String =
            "album/${Uri.encode(platform)}/${Uri.encode(id?.takeIf { it.isNotBlank() } ?: "-")}" +
                "?name=${Uri.encode(name.orEmpty())}"
    }

    /** 歌手详情，参数约定同 [Album] */
    data object Artist : AppRoute("artist/{platform}/{artistId}?name={name}") {
        const val ARG_PLATFORM = "platform"
        const val ARG_ID = "artistId"
        const val ARG_NAME = "name"

        fun route(platform: String, id: String?, name: String?): String =
            "artist/${Uri.encode(platform)}/${Uri.encode(id?.takeIf { it.isNotBlank() } ?: "-")}" +
                "?name=${Uri.encode(name.orEmpty())}"
    }

    data object Playlist : AppRoute("playlist/{playlistId}") {
        const val ARG_ID = "playlistId"

        // id 可能含 / ? # % 空格，不编码会跳错页或直接抛异常
        fun route(id: String): String = "playlist/${Uri.encode(id)}"
    }
}

private data class TabItem(
    /** 路由模板（与 destination.route 比对高亮/弹栈） */
    val route: String,
    val labelZh: String,
    val labelEn: String,
    val icon: ImageVector,
    /** 实际跳转地址；带参模板的 Tab 在此给无参地址 */
    val navigateRoute: String = route,
)

private val tabRoutes = setOf(
    AppRoute.Search.route,
    AppRoute.Library.route,
    AppRoute.Download.route,
    AppRoute.Settings.route,
)

private val tabs = listOf(
    TabItem(AppRoute.Search.route, "搜索", "Search", Icons.Filled.Search),
    TabItem(AppRoute.Library.route, "歌单", "Library", Icons.Filled.LibraryMusic),
    TabItem(AppRoute.Download.route, "下载", "Downloads", Icons.Filled.Download),
    TabItem(
        AppRoute.Settings.route, "设置", "Settings", Icons.Filled.Settings,
        navigateRoute = AppRoute.Settings.route(),
    ),
)

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var themeSettingsRepository: ThemeSettingsRepository

    /** 只为背景漂移的「暂停即停」读播放意图（单例，MiniPlayer 本来就会创建它） */
    @Inject
    lateinit var musicPlayer: MusicPlayer

    @Inject
    lateinit var backgroundImageStore: BackgroundImageStore

    /** 通知点击带 extra [PlaybackIntents.EXTRA_OPEN_PLAYER]=true（
     * PlaybackService 侧约定）。 */
    private val openPlayerRequests = MutableStateFlow(false)

    /** 系统分享（ACTION_SEND text/plain）带进来的文本：跳歌单页导入板块预填。只预填不自动拉取；界面消费后清掉，
     * 避免旋转/重组重复跳页。 */
    private val sharedImportTexts = MutableStateFlow<String?>(null)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppPrefs.init(this)
        intent?.getBooleanExtra(PlaybackIntents.EXTRA_OPEN_PLAYER, false)
            ?.takeIf { it }?.let { openPlayerRequests.value = true }
        handleOpenAudioIntent(intent)
        handleShareIntent(intent)
        enableEdgeToEdge()
        requestNotificationPermissionIfNeeded()
        setContent {
            // 主题配置唯一真相源：设置页改任何一项，这里立刻重组全 App
            val themeSettings by themeSettingsRepository.settings
                .collectAsStateWithLifecycle()
            // 旧版本导入的背景图没有亮度采样：启动后后台补算一次并缓存，
            // 之后「随背景图」文字模式与遮罩兜底才有依据；只跑一次，零常驻开销
            LaunchedEffect(themeSettings.backgroundImagePath) {
                val path = themeSettings.backgroundImagePath ?: return@LaunchedEffect
                themeSettings.backgroundLuminance?.let { _ -> return@LaunchedEffect }
                val luminance = backgroundImageStore.analyzeFile(path)
                    ?: return@LaunchedEffect
                themeSettingsRepository.update { current ->
                    current.takeIf {
                        it.backgroundImagePath == path &&
                            it.backgroundLuminance == null
                    }?.copy(
                        backgroundLuminance = luminance.mean,
                        backgroundLuminanceLow = luminance.low,
                        backgroundLuminanceHigh = luminance.high,
                    ) ?: current
                }
            }
            // 背景漂移许可：只在播放意图翻转时重组根布局，不跟播放状态事件走。
            val driftFlow = remember(musicPlayer) {
                musicPlayer.state.map { it.playWhenReady }.distinctUntilChanged()
            }
            val driftActive by driftFlow
                .collectAsStateWithLifecycle(initialValue = false)
            // 语言/界面偏好：设置页改完这里即时重组（切换语言不需重启）
            val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
            // 动态取色·随当前封面：切歌时提取一次（结果缓存），应用为强调色；
            // 手动色单独保存，切回手动恢复用户选色，不被封面色覆盖
            val coverFlow = remember(musicPlayer) {
                musicPlayer.state.map { it.currentSong?.coverUrl }.distinctUntilChanged()
            }
            val currentCoverUrl by coverFlow
                .collectAsStateWithLifecycle(initialValue = null)
            LaunchedEffect(themeSettings.accentMode, currentCoverUrl) {
                (themeSettings.accentMode != AccentMode.COVER).takeIf { it }?.let { _ ->
                    return@LaunchedEffect
                }
                val cover = currentCoverUrl?.takeIf { it.isNotBlank() }
                    ?: return@LaunchedEffect
                val accent = CoverAccentCache.accentFor(this@MainActivity, cover)
                    ?: return@LaunchedEffect
                themeSettingsRepository.update { current ->
                    current.takeIf { it.accentMode == AccentMode.COVER }
                        ?.copy(accentArgb = accent) ?: current
                }
            }
            CompositionLocalProvider(
                LocalAppLanguage provides appPrefs.language,
                LocalLyricCenterCalculator provides NativeLyricCenterCalculator,
            ) {
            YieYuTheme(settings = themeSettings) {
                AppBackground(
                    settings = themeSettings,
                    driftActive = driftActive,
                    videoWallpaperLayer = { path, playing, jank, modifier ->
                        VideoWallpaperLayer(path, playing, jank, modifier)
                    },
                ) {
                    HapticsGate {
                    MusicAppRoot(
                        openPlayerRequests = openPlayerRequests,
                        onOpenPlayerConsumed = { openPlayerRequests.value = false },
                        sharedImportTexts = sharedImportTexts,
                        onSharedImportConsumed = { sharedImportTexts.value = null },
                    )
                    }
                }
                // 打开软件自动查更新：有新包才弹窗，无更新安静
                AutoUpdatePrompt()
            }
            }
        }
    }

    // launchMode=singleTop：通知点击热启动走这里而不是新建 Activity
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getBooleanExtra(PlaybackIntents.EXTRA_OPEN_PLAYER, false)
            .takeIf { it }?.let { openPlayerRequests.value = true }
        handleOpenAudioIntent(intent)
        handleShareIntent(intent)
    }

    /** 其他 App 分享文本进来：只取 EXTRA_TEXT，跳导入页预填（不自动拉取） */
    private fun handleShareIntent(intent: Intent?) {
        val send = intent?.takeIf {
            it.action == Intent.ACTION_SEND && it.type?.startsWith("text/") == true
        } ?: return
        send.getStringExtra(Intent.EXTRA_TEXT)?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { sharedImportTexts.value = it }
    }

    /** 文件管理器点音频文件打开：只读这一个文件（Intent 授权），读元数据后直接播放并跳播放页；
     * 不扫描它所在的目录。 */
    private fun handleOpenAudioIntent(intent: Intent?) {
        val view = intent?.takeIf { it.action == Intent.ACTION_VIEW } ?: return
        val uri = view.data ?: return
        openPlayerRequests.value = true
        Thread {
            val song = LocalSongReader.read(
                this,
                uri,
                LocalSongReader.displayName(this, uri),
                -1L,
            ) ?: return@Thread
            runOnUiThread { musicPlayer.play(song.toSong()) }
        }.start()
    }

    private fun requestNotificationPermissionIfNeeded() {
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU).takeIf { it }?.let { _ -> return }
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        granted.takeUnless { it }?.let {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
private fun MusicAppRoot(
    openPlayerRequests: MutableStateFlow<Boolean>,
    onOpenPlayerConsumed: () -> Unit,
    sharedImportTexts: MutableStateFlow<String?>,
    onSharedImportConsumed: () -> Unit,
) {
    // 只为了启动它：这个 ViewModel 没有界面，负责在歌变化时写一条播放记录。
    // 挂在根布局是为了让"最近播放"覆盖整个 App，而不是只有歌单页打开时才记。
    hiltViewModel<PlaybackRecorderViewModel>()
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()

    val navController = rememberNavController()
    // 重按设置 Tab 回设置列表的信号（设置子页是内部状态，弹栈到不了）
    var settingsResetTick by remember { mutableStateOf(0) }
    val backStack by navController.currentBackStack.collectAsStateWithLifecycle()
    val currentRoute = backStack.lastOrNull()?.destination?.route
    // 二级页（发现/歌单/专辑/歌手/在线歌单）底栏高亮它的父 Tab：
    // 父 Tab 就是返回栈里离它最近的那个 Tab 路由（从哪个 Tab 进来就亮哪个）
    val selectedTabRoute = backStack
        .mapNotNull { it.destination.route }
        .lastOrNull { it in tabRoutes }
        ?: currentRoute

    // 通知点击 -> 播放页（冷/热启动统一走这里）
    val openPlayer by openPlayerRequests.collectAsStateWithLifecycle()
    LaunchedEffect(openPlayer) {
        openPlayer.takeIf { it }?.let { _ ->
            (navController.currentDestination?.route != AppRoute.Player.route).takeIf { it }?.let { _ ->
                navController.navigate(AppRoute.Player.route) { launchSingleTop = true }
            }
            onOpenPlayerConsumed()
        }
    }
    // 系统分享文本 -> 歌单页导入板块预填（文本经 LibraryRoute 往下传，
    // 消费后清掉流，旋转/重组不重复跳）
    val sharedImportText by sharedImportTexts.collectAsStateWithLifecycle()
    LaunchedEffect(sharedImportText) {
        sharedImportText?.takeIf {
            navController.currentDestination?.route != AppRoute.Library.route
        }?.let { _ ->
            navController.navigate(AppRoute.Library.route) {
                popUpTo(AppRoute.Search.route) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
    }
    // Player 和 Queue 都隐藏底栏：Queue 上还显示 MiniPlayer 的话，
    // Player -> Queue -> MiniPlayer -> Player 交替入栈，返回栈无限增长
    val hideBottomBar = currentRoute == AppRoute.Player.route ||
        currentRoute == AppRoute.Queue.route

    // 返回连点守卫：只有当前目的地还是这一页才退，防止第二下把上一页也退掉
    fun popIf(route: String) {
        route.takeIf { navController.currentDestination?.route == it }
            ?.let { navController.popBackStack() }
    }

    /** 专辑/歌手详情导航防叠栈：栈里已有同类详情页时先把它（含它上面的页）弹掉再进新的，专辑↔歌手交替点不会无限涨栈；
     * 已经在目标页（同平台同 id）则什么都不做。代价是交替链的历史不保留，返回直接回父页面——这正是想要的。 */
    fun navigateDetail(route: String, pattern: String, alreadyThere: Boolean) {
        alreadyThere.takeIf { it }?.let { _ -> return }
        navController.navigate(route) {
            launchSingleTop = true
            popUpTo(pattern) { inclusive = true }
        }
    }

    fun isOnDetail(pattern: String, platform: String, id: String?, idArg: String): Boolean {
        val entry = navController.currentBackStackEntry ?: return false
        val currentPlatform = entry.arguments?.getString(AppRoute.Album.ARG_PLATFORM)
        val currentId = entry.arguments?.getString(idArg)
        val targetId = id?.takeIf { it.isNotBlank() } ?: "-"
        return entry.destination.route == pattern &&
            currentPlatform == platform && currentId == targetId
    }

    // 专辑/歌手入口统一从这里走：有 id 用 id，没有 id 靠名字降级搜，
    // 名字也没有才不跳（调用方已按这个规则决定可不可点，不会点了没反应）
    fun openAlbum(song: Song) {
        (song.albumId.isNullOrBlank() && song.album.isNullOrBlank()).takeIf { it }?.let { _ -> return }
        navigateDetail(
            route = AppRoute.Album.route(song.source.apiValue, song.albumId, song.album),
            pattern = AppRoute.Album.route,
            alreadyThere = isOnDetail(AppRoute.Album.route, song.source.apiValue, song.albumId, AppRoute.Album.ARG_ID),
        )
    }

    fun openArtist(song: Song) {
        // 合唱串「甲/乙」取第一位：artistId 本来就是第一位歌手的
        val name = song.artist.split("/", "、", "&").firstOrNull()?.trim()
        (song.artistId.isNullOrBlank() && name.isNullOrBlank()).takeIf { it }?.let { _ -> return }
        navigateDetail(
            route = AppRoute.Artist.route(song.source.apiValue, song.artistId, name),
            pattern = AppRoute.Artist.route,
            alreadyThere = isOnDetail(AppRoute.Artist.route, song.source.apiValue, song.artistId, AppRoute.Artist.ARG_ID),
        )
    }

    // 底栏 overlay 化 + 转场去位移（返回抖动两轮根因）：第一轮：
    // Scaffold bottomBar 挂载/卸载让 NavHost bottom padding 第一帧跳变约 140dp —— 已改 overlay + 恒定预留高度。
    val density = LocalDensity.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    var bottomBarHeight by remember { mutableStateOf(80.dp) }
    val reservedBottom = bottomBarHeight

    // 切 Tab 统一入口：底栏点击与左右滑共用同一套栈口径
    fun navigateToTab(tab: TabItem) {
        keyboardController?.hide()
        focusManager.clearFocus()
        when (tab.route) {
            AppRoute.Search.route -> {
                val popped = navController.popBackStack(
                    AppRoute.Search.route, false,
                )
                popped.takeUnless { it }?.let { _ ->
                    navController.navigate(tab.navigateRoute) {
                        launchSingleTop = true
                    }
                }
            }
            else -> navController.navigate(tab.navigateRoute) {
                popUpTo(AppRoute.Search.route) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    // 左右滑切底部页：只在四 Tab 页生效，跟手位移，松手过阈值或快甩
    // 切相邻页；详情/播放页不抢手势，页内横滑控件先消费也不抢。
    val tabSwipeOffset = remember { Animatable(0f) }
    val tabSwipeScope = rememberCoroutineScope()
    fun settleTabSwipe() {
        tabSwipeScope.launch {
            tabSwipeOffset.animateTo(0f, spring())
        }
    }

    Box(Modifier.fillMaxSize()) {
        NavHost(
            navController = navController,
            startDestination = AppRoute.Search.route,
            modifier = Modifier
                .fillMaxSize()
                .offset {
                    IntOffset(tabSwipeOffset.value.roundToInt(), 0)
                }
                .pointerInput(currentRoute) {
                    (currentRoute in tabRoutes).takeIf { it }
                        ?: return@pointerInput
                    val velocityTracker = VelocityTracker()
                    val thresholdPx = 64.dp.toPx()
                    detectHorizontalDragGestures(
                        onDragStart = { velocityTracker.resetTracking() },
                        onDragEnd = {
                            val velocity = velocityTracker
                                .calculateVelocity().x
                            val offset = tabSwipeOffset.value
                            val index = tabs.indexOfFirst {
                                it.route == currentRoute
                            }
                            val target = when {
                                offset < -thresholdPx || velocity < -900f ->
                                    tabs.getOrNull(index + 1)
                                offset > thresholdPx || velocity > 900f ->
                                    tabs.getOrNull(index - 1)
                                else -> null
                            }
                            target?.let { navigateToTab(it) }
                            settleTabSwipe()
                        },
                        onDragCancel = { settleTabSwipe() },
                    ) { change, dragAmount ->
                        change.consume()
                        velocityTracker.addPosition(
                            change.uptimeMillis, change.position,
                        )
                        val index = tabs.indexOfFirst {
                            it.route == currentRoute
                        }
                        val next = tabSwipeOffset.value + dragAmount
                        val atEdge = (index <= 0 && next > 0f) ||
                            (index >= tabs.lastIndex && next < 0f)
                        val resisted = when {
                            atEdge -> tabSwipeOffset.value +
                                dragAmount * 0.35f
                            else -> next
                        }
                        tabSwipeScope.launch {
                            tabSwipeOffset.snapTo(resisted)
                        }
                    }
                },
            // 转场只淡入淡出：整页位移与底栏/毛玻璃/下拉收起叠加是抖动源
            enterTransition = { fadeIn(tween(220)) },
            exitTransition = { fadeOut(tween(200)) },
            popEnterTransition = { fadeIn(tween(220)) },
            popExitTransition = { fadeOut(tween(200)) },
        ) {
            composable(AppRoute.Search.route) {
                BottomReservedPage(reservedBottom) {
                SearchRoute(
                    header = {
                        Column {
                            HomeGreetingHeader(fallbackZh = "夜雨音乐", fallbackEn = "Yieyu Music")
                            Button(onClick = {
                                navController.navigate(AppRoute.ListenTogether.route) {
                                    launchSingleTop = true
                                }
                            }) { Text("一起听歌") }
                        }
                    },
                    onOpenDiscover = {
                        navController.navigate(AppRoute.Discover.route) { launchSingleTop = true }
                    },
                    onOpenArtist = ::openArtist,
                    onOpenAlbum = ::openAlbum,
                    onOpenPlaylist = { playlist ->
                        navController.navigate(AppRoute.Playlist.route(playlist.id)) {
                            launchSingleTop = true
                        }
                    },
                )
                            }
            }
            composable(AppRoute.Library.route) {
                BottomReservedPage(reservedBottom) {
                LibraryRoute(
                    onOpenPlaylist = { id ->
                        navController.navigate(AppRoute.Playlist.route(id)) { launchSingleTop = true }
                    },
                    onOpenArtist = ::openArtist,
                    onOpenAlbum = ::openAlbum,
                    onOpenArtistByRef = { platform, id, name ->
                        navigateDetail(
                            route = AppRoute.Artist.route(platform, id, name),
                            pattern = AppRoute.Artist.route,
                            alreadyThere = isOnDetail(
                                AppRoute.Artist.route, platform, id,
                                AppRoute.Artist.ARG_ID,
                            ),
                        )
                    },
                    sharedImportText = sharedImportText,
                    onSharedImportConsumed = onSharedImportConsumed,
                    externalPages = LibraryExternalPages(
                        playground = { onMessage, onOpenArtist, onOpenAlbum ->
                            PlaygroundHost(
                                onMessage = onMessage,
                                onOpenArtist = onOpenArtist,
                                onOpenAlbum = onOpenAlbum,
                                togetherContent = { ListenTogetherBody() },
                            )
                        },
                        creative = { onMessage -> CreativeToolsPage(onMessage = onMessage) },
                        proTools = { onMessage -> ProToolsHost(onMessage = onMessage) },
                        recorder = { HiResRecorderPage() },
                        discoverySmart = { onMessage, onOpenArtist, onOpenAlbum ->
                            DiscoverySmartPage(
                                onMessage = onMessage,
                                onOpenArtist = onOpenArtist,
                                onOpenAlbum = onOpenAlbum,
                            )
                        },
                    ),
                )
                            }
            }
            composable(
                route = AppRoute.Playlist.route,
                arguments = listOf(navArgument(AppRoute.Playlist.ARG_ID) { type = NavType.StringType }),
            ) {
                BottomReservedPage(reservedBottom) {
                PlaylistRoute(
                    onBack = { popIf(AppRoute.Playlist.route) },
                    onOpenArtist = ::openArtist,
                    onOpenAlbum = ::openAlbum,
                )
                            }
            }
            composable(AppRoute.Download.route) {
                BottomReservedPage(reservedBottom) {
                DownloadRoute(onOpenArtist = ::openArtist, onOpenAlbum = ::openAlbum)
                            }
            }
            composable(
                route = AppRoute.Settings.route,
                arguments = listOf(
                    navArgument(AppRoute.Settings.ARG_PAGE) {
                        type = NavType.StringType
                        defaultValue = ""
                    },
                ),
            ) { entry ->
                BottomReservedPage(reservedBottom) {
                    SettingsRoute(
                        resetToListTick = settingsResetTick,
                        externalPages = SettingsExternalPages(
                            together = { ListenTogetherBody() },
                            stem = { StemPage() },
                            practice = { PracticePage() },
                            hearing = { HearingPage() },
                            spatial = { SpatialPage() },
                            roomIr = { RoomIrPage() },
                            gestureSkip = { GestureSkipPage() },
                            focusStats = { FocusAndStatsPage() },
                            greetingSection = { HomeGreetingSettingsSection() },
                            dlnaSection = { DlnaSettingsSection() },
                            alarmSection = { MusicAlarmSettingsSection() },
                        ),
                        initialPage = SettingsPage.entries.firstOrNull {
                            it.name ==
                                entry.arguments
                                    ?.getString(AppRoute.Settings.ARG_PAGE)
                        },
                    )
                }
            }
            composable(AppRoute.Player.route) {
                PlayerRoute(
                    onBack = { popIf(AppRoute.Player.route) },
                    onOpenQueue = {
                        navController.navigate(AppRoute.Queue.route) { launchSingleTop = true }
                    },
                    onOpenArtist = ::openArtist,
                    onOpenAlbum = ::openAlbum,
                    onOpenLyricSettings = {
                        navController.navigate(
                            AppRoute.Settings.route(SettingsPage.LYRIC_APP),
                        ) { launchSingleTop = true }
                    },
                )
            }
            composable(AppRoute.ListenTogether.route) {
                BottomReservedPage(reservedBottom) {
                    ListenTogetherRoute(onBack = { popIf(AppRoute.ListenTogether.route) })
                }
            }
            composable(AppRoute.Queue.route) {
                QueueRoute(onBack = { popIf(AppRoute.Queue.route) })
            }

            composable(AppRoute.Discover.route) {
                BottomReservedPage(reservedBottom) {
                DiscoverRoute(
                    onBack = { popIf(AppRoute.Discover.route) },
                    onOpenPlaylist = { id ->
                        navController.navigate(AppRoute.OnlinePlaylist.route(id)) { launchSingleTop = true }
                    },
                )
                            }
            }
            composable(
                route = AppRoute.OnlinePlaylist.route,
                arguments = listOf(navArgument(AppRoute.OnlinePlaylist.ARG_ID) { type = NavType.StringType }),
            ) {
                BottomReservedPage(reservedBottom) {
                OnlinePlaylistRoute(
                    onBack = { popIf(AppRoute.OnlinePlaylist.route) },
                    onOpenArtist = ::openArtist,
                    onOpenAlbum = ::openAlbum,
                )
                            }
            }
            composable(
                route = AppRoute.Album.route,
                arguments = listOf(
                    navArgument(AppRoute.Album.ARG_PLATFORM) { type = NavType.StringType },
                    navArgument(AppRoute.Album.ARG_ID) { type = NavType.StringType },
                    navArgument(AppRoute.Album.ARG_NAME) {
                        type = NavType.StringType
                        defaultValue = ""
                    },
                ),
            ) {
                BottomReservedPage(reservedBottom) {
                AlbumRoute(
                    onBack = { popIf(AppRoute.Album.route) },
                    onOpenArtist = { platform, id, name ->
                        navigateDetail(
                            route = AppRoute.Artist.route(platform, id, name),
                            pattern = AppRoute.Artist.route,
                            alreadyThere = isOnDetail(AppRoute.Artist.route, platform, id, AppRoute.Artist.ARG_ID),
                        )
                    },
                    onOpenAlbum = ::openAlbum,
                    onOpenArtistSong = ::openArtist,
                )
                            }
            }
            composable(
                route = AppRoute.Artist.route,
                arguments = listOf(
                    navArgument(AppRoute.Artist.ARG_PLATFORM) { type = NavType.StringType },
                    navArgument(AppRoute.Artist.ARG_ID) { type = NavType.StringType },
                    navArgument(AppRoute.Artist.ARG_NAME) {
                        type = NavType.StringType
                        defaultValue = ""
                    },
                ),
            ) {
                BottomReservedPage(reservedBottom) {
                ArtistRoute(
                    onBack = { popIf(AppRoute.Artist.route) },
                    onOpenAlbum = { album ->
                        navigateDetail(
                            route = AppRoute.Album.route(album.source.apiValue, album.id, album.name),
                            pattern = AppRoute.Album.route,
                            alreadyThere = isOnDetail(
                                AppRoute.Album.route,
                                album.source.apiValue,
                                album.id,
                                AppRoute.Album.ARG_ID,
                            ),
                        )
                    },
                    onOpenArtistSong = ::openArtist,
                    onOpenAlbumSong = ::openAlbum,
                    onOpenSimilarArtist = { platform, id, name ->
                        navigateDetail(
                            route = AppRoute.Artist.route(platform, id, name),
                            pattern = AppRoute.Artist.route,
                            alreadyThere = isOnDetail(
                                AppRoute.Artist.route,
                                platform,
                                id,
                                AppRoute.Artist.ARG_ID,
                            ),
                        )
                    },
                )
                            }
            }
        }
        AnimatedVisibility(
            visible = !hideBottomBar,
            modifier = Modifier.align(Alignment.BottomCenter),
            // 底栏转场期间静止只淡变：滑动采样毛玻璃 + 与页面位移叠加会抖
            enter = fadeIn(tween(240)),
            exit = fadeOut(tween(180)),
        ) {
            Column(
                Modifier
                    .navigationBarsPadding()
                    .onSizeChanged { size ->
                        val height = with(density) { size.height.toDp() }
                        (height > 0.dp).takeIf { it }?.let { _ -> bottomBarHeight = height }
                    },
            ) {
                appPrefs.miniPlayerEnabled.takeIf { it }?.let { _ ->
                    MiniPlayerRoute(
                        onOpenPlayer = {
                            navController.navigate(AppRoute.Player.route) {
                                launchSingleTop = true
                            }
                        },
                    )
                }
                NavigationBar(
                    // 透明悬浮（默认）：与上方迷你播放条同为真透明，不采样模糊、不铺玻璃色底、不画顶描边，整条底栏只剩图标/文字/选中指示；
                    // 实色贴底才铺不透明底色
                    containerColor = listOf(
                        MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                        Color.Transparent,
                    )[(appPrefs.bottomBarStyle == BottomBarStyle.GLASS)
                        .compareTo(false)],
                    tonalElevation = 0.dp,
                ) {
                    tabs.forEach { tab ->
                        NavigationBarItem(
                            selected = selectedTabRoute == tab.route,
                            onClick = {
                                // 设置页搜索框聚焦时键盘盖住底栏、焦点还留在
                                // 设置页：先收键盘清焦点，点搜索主页才真跳回去
                                when {
                                    selectedTabRoute == tab.route -> {
                                        keyboardController?.hide()
                                        focusManager.clearFocus()
                                        // 重按当前 Tab 回根页面（可关）：普通 Tab 弹栈；设置子页是内部状态、当前路由恒为设置模板，弹栈条件永远不成立，
                                        // 改发回列表信号
                                        appPrefs.retapTabToRoot.takeIf { it }?.let { _ ->
                                            when {
                                                tab.route == AppRoute.Settings.route &&
                                                    currentRoute == tab.route ->
                                                    settingsResetTick++
                                                currentRoute != tab.route ->
                                                    navController.popBackStack(
                                                        tab.route, false,
                                                    )
                                            }
                                        }
                                    }
                                    else -> navigateToTab(tab)
                                }
                            },
                            icon = {
                                Icon(
                                    tab.icon,
                                    contentDescription = tr(tab.labelZh, tab.labelEn),
                                )
                            },
                            label = listOf<(@Composable () -> Unit)?>(
                                null,
                                {
                                    Text(
                                        tr(tab.labelZh, tab.labelEn),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                },
                            )[appPrefs.bottomBarLabels.compareTo(false)],
                            colors = NavigationBarItemDefaults.colors(
                                indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                            ),
                        )
                    }
                }
            }
        }
    }
}

/** 普通页面容器：顶部避状态栏、底部避开 overlay 底栏（MiniPlayer+导航栏）。预留高度恒定（底栏实测高），
 * 进出播放页时本页布局不变，转场只做位移/淡入淡出——这是返回不抖的关键。 */
@Composable
private fun BottomReservedPage(reservedBottom: Dp, content: @Composable () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(bottom = reservedBottom),
    ) {
        content()
    }
}

/** 震动开关门控：设置页写 app_prefs/haptics_enabled，关掉时全 App 震动静默 */
@Composable
private fun HapticsGate(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val prefs = remember(context) {
        context.getSharedPreferences("app_prefs", android.content.Context.MODE_PRIVATE)
    }
    var enabled by remember(prefs) {
        mutableStateOf(prefs.getBoolean("haptics_enabled", true))
    }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            (key == "haptics_enabled").takeIf { it }?.let { _ ->
                enabled = prefs.getBoolean("haptics_enabled", true)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    enabled.takeIf { it }?.let { _ ->
        content()
    } ?: CompositionLocalProvider(
        LocalHapticFeedback provides NoOpHapticFeedback,
    ) {
        content()
    }
}

private object NoOpHapticFeedback : HapticFeedback {
    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) = Unit
}
