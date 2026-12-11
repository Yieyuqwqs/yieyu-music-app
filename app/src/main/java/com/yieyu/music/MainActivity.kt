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
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.ThemeSettingsRepository
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.domain.util.PlaybackIntents
import com.yieyu.core.ui.AppBackground
import com.yieyu.core.ui.BackgroundImageStore
import com.yieyu.core.ui.glassBarBackground
import com.yieyu.core.ui.YieYuTheme
import com.yieyu.feature.player.MiniPlayerRoute
import com.yieyu.feature.player.PlayerRoute
import com.yieyu.feature.player.QueueRoute
import com.yieyu.feature.search.SearchRoute
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/** 路由表 */
sealed class AppRoute(val route: String) {
    data object Search : AppRoute("search")
    data object Library : AppRoute("library")
    data object Download : AppRoute("download")
    data object Settings : AppRoute("settings")
    data object Player : AppRoute("player")
    data object Queue : AppRoute("queue")

    /**
     * 自建歌单详情。
     *
     * 路由模板里带参数，实际跳转用 [route] 拼 id——不要直接拿 [route] 去 navigate，
     * 那样会跳到一个 id 字面量为 "{playlistId}" 的页面。
     */
    /** 发现页（推荐歌单 + 榜单），从搜索页顶部进入 */
    data object Discover : AppRoute("discover")

    /** 在线歌单 / 榜单详情 */
    data object OnlinePlaylist : AppRoute("online/{onlinePlaylistId}") {
        const val ARG_ID = "onlinePlaylistId"

        // id 可能含 / ? # % 空格，不编码会跳错页或直接抛异常
        fun route(id: String): String = "online/${Uri.encode(id)}"
    }

    /**
     * 专辑详情。带平台和专辑名：非网易云没有目录接口，详情页靠平台+名字降级搜索；
     * 平台不给 albumId（或老数据没有）时 id 传 "-"，只靠名字也能进。
     */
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

private data class TabItem(val route: String, val label: String, val icon: ImageVector)

private val tabs = listOf(
    TabItem(AppRoute.Search.route, "搜索", Icons.Filled.Search),
    TabItem(AppRoute.Library.route, "歌单", Icons.Filled.LibraryMusic),
    TabItem(AppRoute.Download.route, "下载", Icons.Filled.Download),
    TabItem(AppRoute.Settings.route, "设置", Icons.Filled.Settings),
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

    /**
     * 通知点击带 extra [PlaybackIntents.EXTRA_OPEN_PLAYER]=true（PlaybackService 侧约定）。
     * 冷启动在 onCreate 读、热启动在 onNewIntent 读，统一汇到这个流，
     * 界面消费后清掉，避免旋转/重组时重复跳播放页。
     */
    private val openPlayerRequests = MutableStateFlow(false)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra(PlaybackIntents.EXTRA_OPEN_PLAYER, false) == true) {
            openPlayerRequests.value = true
        }
        enableEdgeToEdge()
        StartupTracer.mark("Activity: onCreate begin")
        requestNotificationPermissionIfNeeded()
        StartupTracer.mark("Activity: before setContent")
        setContent {
            // 主题配置唯一真相源：设置页改任何一项，这里立刻重组全 App
            val themeSettings by themeSettingsRepository.settings
                .collectAsStateWithLifecycle()
            // 旧版本导入的背景图没有亮度采样：启动后后台补算一次并缓存，
            // 之后「随背景图」文字模式与遮罩兜底才有依据；只跑一次，零常驻开销
            LaunchedEffect(themeSettings.backgroundImagePath) {
                val path = themeSettings.backgroundImagePath ?: return@LaunchedEffect
                if (themeSettings.backgroundLuminance != null) return@LaunchedEffect
                val luminance = backgroundImageStore.analyzeFile(path)
                    ?: return@LaunchedEffect
                themeSettingsRepository.update { current ->
                    if (current.backgroundImagePath == path &&
                        current.backgroundLuminance == null
                    ) {
                        current.copy(
                            backgroundLuminance = luminance.mean,
                            backgroundLuminanceLow = luminance.low,
                            backgroundLuminanceHigh = luminance.high,
                        )
                    } else {
                        current
                    }
                }
            }
            // 背景漂移许可：只在播放意图翻转时重组根布局，不跟播放状态事件走
            val driftActive by musicPlayer.state
                .map { it.playWhenReady }
                .distinctUntilChanged()
                .collectAsStateWithLifecycle(initialValue = false)
            YieYuTheme(settings = themeSettings) {
                AppBackground(settings = themeSettings, driftActive = driftActive) {
                    HapticsGate {
                    MusicAppRoot(
                        openPlayerRequests = openPlayerRequests,
                        onOpenPlayerConsumed = { openPlayerRequests.value = false },
                    )
                    }
                }
            }
        }
    }

    // launchMode=singleTop：通知点击热启动走这里而不是新建 Activity
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(PlaybackIntents.EXTRA_OPEN_PLAYER, false)) {
            openPlayerRequests.value = true
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
private fun MusicAppRoot(
    openPlayerRequests: MutableStateFlow<Boolean>,
    onOpenPlayerConsumed: () -> Unit,
) {
    // 只为了启动它：这个 ViewModel 没有界面，负责在歌变化时写一条播放记录。
    // 挂在根布局是为了让"最近播放"覆盖整个 App，而不是只有歌单页打开时才记。
    hiltViewModel<PlaybackRecorderViewModel>()

    val navController = rememberNavController()
    val backStack by navController.currentBackStack.collectAsStateWithLifecycle()
    val currentRoute = backStack.lastOrNull()?.destination?.route
    // 二级页（发现/歌单/专辑/歌手/在线歌单）底栏高亮它的父 Tab：
    // 父 Tab 就是返回栈里离它最近的那个 Tab 路由（从哪个 Tab 进来就亮哪个）
    val tabRoutes = tabs.map { it.route }.toSet()
    val selectedTabRoute = backStack
        .mapNotNull { it.destination.route }
        .lastOrNull { it in tabRoutes }
        ?: currentRoute

    // 通知点击 -> 播放页（冷/热启动统一走这里）
    val openPlayer by openPlayerRequests.collectAsStateWithLifecycle()
    LaunchedEffect(openPlayer) {
        if (openPlayer) {
            if (navController.currentDestination?.route != AppRoute.Player.route) {
                navController.navigate(AppRoute.Player.route) { launchSingleTop = true }
            }
            onOpenPlayerConsumed()
        }
    }
    // Player 和 Queue 都隐藏底栏：Queue 上还显示 MiniPlayer 的话，
    // Player -> Queue -> MiniPlayer -> Player 交替入栈，返回栈无限增长
    val hideBottomBar = currentRoute == AppRoute.Player.route ||
        currentRoute == AppRoute.Queue.route

    // 返回连点守卫：只有当前目的地还是这一页才退，防止第二下把上一页也退掉
    fun popIf(route: String) {
        if (navController.currentDestination?.route == route) {
            navController.popBackStack()
        }
    }

    /**
     * 专辑/歌手详情导航防叠栈：栈里已有同类详情页时先把它（含它上面的页）弹掉再进新的，
     * 专辑↔歌手交替点不会无限涨栈；已经在目标页（同平台同 id）则什么都不做。
     * 代价是交替链的历史不保留，返回直接回父页面——这正是想要的。
     */
    fun navigateDetail(route: String, pattern: String, alreadyThere: Boolean) {
        if (alreadyThere) return
        navController.navigate(route) {
            launchSingleTop = true
            popUpTo(pattern) { inclusive = true }
        }
    }

    fun isOnDetail(pattern: String, platform: String, id: String?, idArg: String): Boolean {
        val entry = navController.currentBackStackEntry ?: return false
        if (entry.destination.route != pattern) return false
        val currentPlatform = entry.arguments?.getString(AppRoute.Album.ARG_PLATFORM)
        val currentId = entry.arguments?.getString(idArg)
        val targetId = id?.takeIf { it.isNotBlank() } ?: "-"
        return currentPlatform == platform && currentId == targetId
    }

    // 专辑/歌手入口统一从这里走：有 id 用 id，没有 id 靠名字降级搜，
    // 名字也没有才不跳（调用方已按这个规则决定可不可点，不会点了没反应）
    fun openAlbum(song: Song) {
        if (song.albumId.isNullOrBlank() && song.album.isNullOrBlank()) return
        navigateDetail(
            route = AppRoute.Album.route(song.source.apiValue, song.albumId, song.album),
            pattern = AppRoute.Album.route,
            alreadyThere = isOnDetail(AppRoute.Album.route, song.source.apiValue, song.albumId, AppRoute.Album.ARG_ID),
        )
    }

    fun openArtist(song: Song) {
        // 合唱串「甲/乙」取第一位：artistId 本来就是第一位歌手的
        val name = song.artist.split("/", "、", "&").firstOrNull()?.trim()
        if (song.artistId.isNullOrBlank() && name.isNullOrBlank()) return
        navigateDetail(
            route = AppRoute.Artist.route(song.source.apiValue, song.artistId, name),
            pattern = AppRoute.Artist.route,
            alreadyThere = isOnDetail(AppRoute.Artist.route, song.source.apiValue, song.artistId, AppRoute.Artist.ARG_ID),
        )
    }

    // 底栏 overlay 化（返回抖动根因修复）：
    // 旧实现 Scaffold(bottomBar={ if(!hide) MiniPlayer+NavigationBar })，
    // 进/出播放页时 bottomBar 瞬间挂载/卸载，Scaffold 给 NavHost 的
    // bottom padding 在转场第一帧跳变约 140dp，两个页面同时被重新布局，
    // 表现为上下抖动/闪跳。现在：
    // - NavHost 恒定 fillMaxSize，转场期间布局尺寸零变化，只做位移/淡入淡出；
    // - 底栏是底部 overlay，AnimatedVisibility 滑入滑出，不参与内容布局；
    // - 普通页面用恒定预留高度（实测底栏高）避开底栏，播放页/队列全屏；
    // - MiniPlayer 出现/消失导致底栏变高时，预留高度平滑动画过渡不跳变。
    val density = LocalDensity.current
    var bottomBarHeight by remember { mutableStateOf(80.dp) }
    val reservedBottom by animateDpAsState(
        targetValue = bottomBarHeight,
        animationSpec = tween(300),
        label = "reserved-bottom",
    )

    Box(Modifier.fillMaxSize()) {
        NavHost(
            navController = navController,
            startDestination = AppRoute.Search.route,
            modifier = Modifier.fillMaxSize(),
            enterTransition = {
                if (targetState.destination.route == AppRoute.Player.route) {
                    slideInVertically(tween(320)) { height -> height }
                } else {
                    fadeIn(tween(200))
                }
            },
            exitTransition = { fadeOut(tween(200)) },
            popEnterTransition = { fadeIn(tween(200)) },
            popExitTransition = {
                if (initialState.destination.route == AppRoute.Player.route) {
                    slideOutVertically(tween(300)) { height -> height }
                } else {
                    fadeOut(tween(200))
                }
            },
        ) {
            composable(AppRoute.Search.route) {
                BottomReservedPage(reservedBottom) {
                SearchRoute(
                    onOpenDiscover = {
                        navController.navigate(AppRoute.Discover.route) { launchSingleTop = true }
                    },
                    onOpenArtist = ::openArtist,
                    onOpenAlbum = ::openAlbum,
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
            composable(AppRoute.Settings.route) {
                BottomReservedPage(reservedBottom) { SettingsRoute()                 }
            }
            composable(AppRoute.Player.route) {
                PlayerRoute(
                    onBack = { popIf(AppRoute.Player.route) },
                    onOpenQueue = {
                        navController.navigate(AppRoute.Queue.route) { launchSingleTop = true }
                    },
                    onOpenArtist = ::openArtist,
                    onOpenAlbum = ::openAlbum,
                )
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
                )
                            }
            }
        }
        AnimatedVisibility(
            visible = !hideBottomBar,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(tween(300)) { it } + fadeIn(tween(300)),
            exit = slideOutVertically(tween(280)) { it } + fadeOut(tween(200)),
        ) {
            Column(
                Modifier
                    .navigationBarsPadding()
                    .onSizeChanged { size ->
                        val height = with(density) { size.height.toDp() }
                        if (height > 0.dp) bottomBarHeight = height
                    },
            ) {
                MiniPlayerRoute(
                    onOpenPlayer = {
                        navController.navigate(AppRoute.Player.route) { launchSingleTop = true }
                    },
                )
                NavigationBar(
                    // 真毛玻璃：采样全 App 背景层模糊（低版本自动加重底色）
                    modifier = Modifier.glassBarBackground(),
                    containerColor = Color.Transparent,
                    tonalElevation = 0.dp,
                ) {
                    tabs.forEach { tab ->
                        NavigationBarItem(
                            selected = selectedTabRoute == tab.route,
                            onClick = {
                                if (selectedTabRoute == tab.route) {
                                    // 重按当前 Tab：弹回该 Tab 的根页面
                                    // （已经在根页面时 popBackStack 返回 false，什么都不发生）
                                    if (currentRoute != tab.route) {
                                        navController.popBackStack(tab.route, false)
                                    }
                                } else {
                                    navController.navigate(tab.route) {
                                        popUpTo(AppRoute.Search.route) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                            },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label, style = MaterialTheme.typography.labelSmall) },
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

/**
 * 普通页面容器：顶部避状态栏、底部避开 overlay 底栏（MiniPlayer+导航栏）。
 * 预留高度恒定（底栏实测高），进出播放页时本页布局不变，
 * 转场只做位移/淡入淡出——这是返回不抖的关键。
 * 播放页/队列不包这一层，全屏显示（各自内部处理 insets）。
 */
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
            if (key == "haptics_enabled") {
                enabled = prefs.getBoolean("haptics_enabled", true)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    if (enabled) {
        content()
    } else {
        CompositionLocalProvider(LocalHapticFeedback provides NoOpHapticFeedback) {
            content()
        }
    }
}

private object NoOpHapticFeedback : HapticFeedback {
    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) = Unit
}
