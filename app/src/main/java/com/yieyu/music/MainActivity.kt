package com.yieyu.music

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.navArgument
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.yieyu.core.ui.AppBackground
import com.yieyu.core.ui.YieYuTheme
import com.yieyu.feature.player.MiniPlayerRoute
import com.yieyu.feature.player.PlayerRoute
import com.yieyu.feature.player.QueueRoute
import com.yieyu.feature.search.SearchRoute
import dagger.hilt.android.AndroidEntryPoint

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

        fun route(id: String): String = "online/$id"
    }

    /** 专辑详情 */
    data object Album : AppRoute("album/{albumId}") {
        const val ARG_ID = "albumId"

        fun route(id: String): String = "album/$id"
    }

    /** 歌手详情 */
    data object Artist : AppRoute("artist/{artistId}") {
        const val ARG_ID = "artistId"

        fun route(id: String): String = "artist/$id"
    }

    data object Playlist : AppRoute("playlist/{playlistId}") {
        const val ARG_ID = "playlistId"

        fun route(id: String): String = "playlist/$id"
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

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        StartupTracer.mark("Activity: onCreate begin")
        requestNotificationPermissionIfNeeded()
        StartupTracer.mark("Activity: before setContent")
        setContent {
            YieYuTheme {
                AppBackground {
                    MusicAppRoot()
                }
            }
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
private fun MusicAppRoot() {
    // 只为了启动它：这个 ViewModel 没有界面，负责在歌变化时写一条播放记录。
    // 挂在根布局是为了让"最近播放"覆盖整个 App，而不是只有歌单页打开时才记。
    hiltViewModel<PlaybackRecorderViewModel>()

    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val isPlayerRoute = currentRoute == AppRoute.Player.route

    Scaffold(
        containerColor = Color.Transparent,
        bottomBar = {
            Column(Modifier.navigationBarsPadding()) {
                if (!isPlayerRoute) {
                    MiniPlayerRoute(
                        onOpenPlayer = {
                            navController.navigate(AppRoute.Player.route) { launchSingleTop = true }
                        },
                    )
                    NavigationBar(
                        containerColor = Color.White.copy(alpha = 0.78f),
                        tonalElevation = 0.dp,
                    ) {
                        tabs.forEach { tab ->
                            NavigationBarItem(
                                selected = currentRoute == tab.route,
                                onClick = {
                                    if (currentRoute != tab.route) {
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
        },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = AppRoute.Search.route,
            modifier = Modifier.fillMaxSize().padding(padding),
        ) {
            composable(AppRoute.Search.route) {
                SearchRoute(
                    onOpenDiscover = {
                        navController.navigate(AppRoute.Discover.route) { launchSingleTop = true }
                    },
                )
            }
            composable(AppRoute.Library.route) {
                LibraryRoute(
                    onOpenPlaylist = { id ->
                        navController.navigate(AppRoute.Playlist.route(id)) { launchSingleTop = true }
                    },
                )
            }
            composable(
                route = AppRoute.Playlist.route,
                arguments = listOf(navArgument(AppRoute.Playlist.ARG_ID) { type = NavType.StringType }),
            ) {
                PlaylistRoute(onBack = { navController.popBackStack() })
            }
            composable(AppRoute.Download.route) { DownloadScreen() }
            composable(AppRoute.Settings.route) { SettingsRoute() }
            composable(AppRoute.Player.route) {
                PlayerRoute(
                    onBack = { navController.popBackStack() },
                    onOpenQueue = {
                        navController.navigate(AppRoute.Queue.route) { launchSingleTop = true }
                    },
                )
            }
            composable(AppRoute.Queue.route) {
                QueueRoute(onBack = { navController.popBackStack() })
            }

            composable(AppRoute.Discover.route) {
                DiscoverRoute(
                    onBack = { navController.popBackStack() },
                    onOpenPlaylist = { id ->
                        navController.navigate(AppRoute.OnlinePlaylist.route(id)) { launchSingleTop = true }
                    },
                )
            }
            composable(
                route = AppRoute.OnlinePlaylist.route,
                arguments = listOf(navArgument(AppRoute.OnlinePlaylist.ARG_ID) { type = NavType.StringType }),
            ) {
                OnlinePlaylistRoute(onBack = { navController.popBackStack() })
            }
            composable(
                route = AppRoute.Album.route,
                arguments = listOf(navArgument(AppRoute.Album.ARG_ID) { type = NavType.StringType }),
            ) {
                AlbumRoute(onBack = { navController.popBackStack() })
            }
            composable(
                route = AppRoute.Artist.route,
                arguments = listOf(navArgument(AppRoute.Artist.ARG_ID) { type = NavType.StringType }),
            ) {
                ArtistRoute(
                    onBack = { navController.popBackStack() },
                    onOpenAlbum = { id ->
                        navController.navigate(AppRoute.Album.route(id)) { launchSingleTop = true }
                    },
                )
            }
        }
    }
}
