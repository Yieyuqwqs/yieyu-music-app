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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.yieyu.feature.player.MiniPlayerRoute
import com.yieyu.feature.player.PlayerRoute
import com.yieyu.feature.player.QueueRoute
import com.yieyu.feature.search.SearchRoute
import dagger.hilt.android.AndroidEntryPoint

/** 全局路由表 */
sealed class AppRoute(val route: String) {
    data object Search : AppRoute("search")
    data object Player : AppRoute("player")
    data object Queue : AppRoute("queue")
}

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* 拒绝也不影响前景播放，只是看不到通知栏控制 */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestNotificationPermissionIfNeeded()
        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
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
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route

    Column(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
    ) {
        NavHost(
            navController = navController,
            startDestination = AppRoute.Search.route,
            modifier = Modifier.weight(1f),
        ) {
            composable(AppRoute.Search.route) {
                SearchRoute()
            }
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
        }

        // 全局迷你播放条：播放页自己铺满，其余页面挂底部
        if (currentRoute != AppRoute.Player.route) {
            MiniPlayerRoute(
                onOpenPlayer = {
                    navController.navigate(AppRoute.Player.route) { launchSingleTop = true }
                },
            )
        }
    }
}
