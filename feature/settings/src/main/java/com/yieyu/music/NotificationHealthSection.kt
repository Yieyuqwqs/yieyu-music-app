package com.yieyu.music

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.yieyu.core.domain.util.RomBackgroundGuide
import kotlinx.coroutines.launch


/** 锁屏/状态栏播控的真实状态与引导：权限被拒、渠道被关低/关死、电池优化杀后台，任何一项都会让「歌在放、锁屏没播控」，
 * 且程序都改不了（渠道重要性只有用户能改），只能如实展示 + 跳系统设置。 */
@Composable
internal fun NotificationHealthSection() {
    val context = LocalContext.current
    var refreshTick by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            (event == Lifecycle.Event.ON_RESUME).takeIf { it }?.let { _ -> refreshTick++ }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { refreshTick++ }

    // refreshTick 变化即重读系统状态（纯本地查询，零网络零重活）
    val health = remember(refreshTick) { readNotificationHealth(context) }
    // 国产 ROM 的自启动/后台开关没有统一入口、程序读不到也改不了：
    // 按厂商如实告诉用户去哪儿开什么，并给应用详情的直达入口
    val romGuide = remember { RomBackgroundGuide.forManufacturer(Build.MANUFACTURER) }

    SettingRows(
        listOf(
            SettingRow.Title(id = "health.title", text = "锁屏 / 状态栏播控状态"),
            SettingRow.Info(
                id = "health.permission.info",
                label = "通知权限",
                value = when {
                    health.permissionGranted && health.notificationsEnabled -> "已允许"
                    !health.permissionGranted -> "未允许（锁屏与状态栏都不会显示）"
                    else -> "系统里已关闭本应用通知"
                },
            ),
            SettingRow.Info(
                id = "health.channel.info",
                label = "「播放控制」渠道",
                value = when (health.channelImportance) {
                    null -> "尚未创建（播放一次后生成）"
                    NotificationManager.IMPORTANCE_NONE -> "已被关成「无」，程序改不回来"
                    NotificationManager.IMPORTANCE_MIN,
                    NotificationManager.IMPORTANCE_LOW,
                    -> "被关低，锁屏/状态栏可能不显示"
                    else -> "正常"
                },
            ),
            SettingRow.Info(
                id = "health.lockscreen.info",
                label = "锁屏显示",
                value = when (health.lockscreenVisibility) {
                    null -> "渠道尚未创建（播放一次后生成）"
                    Notification.VISIBILITY_PUBLIC -> "正常，锁屏可见播控"
                    Notification.VISIBILITY_PRIVATE -> "被设为隐藏敏感内容，锁屏可能只显示图标"
                    Notification.VISIBILITY_SECRET -> "被设为锁屏不显示，程序改不回来"
                    else -> "正常"
                },
            ),
            SettingRow.Info(
                id = "health.battery.info",
                label = "后台运行（电池优化）",
                value = "受电池优化限制，息屏可能被杀后台",
                altValue = "已放行，息屏不易被杀",
                useAlt = health.ignoringBatteryOptimizations,
            ),
            SettingRow.Action(
                id = "health.permission.action",
                action = SettingAction(
                    label = "请求通知权限",
                    onClick = {
                        permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    },
                ),
                visible = !health.permissionGranted &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
            ),
            SettingRow.Action(
                id = "health.notifications.action",
                action = SettingAction(
                    label = "去系统设置打开通知（并允许锁屏显示）",
                    onClick = { openAppNotificationSettings(context) },
                ),
                visible = !health.notificationsEnabled || !health.permissionGranted,
            ),
            SettingRow.Action(
                id = "health.channel.action",
                action = SettingAction(
                    label = "去把「播放控制」渠道调回默认重要性",
                    onClick = { openChannelNotificationSettings(context) },
                ),
                visible = health.channelImportance != null &&
                    health.channelImportance < NotificationManager.IMPORTANCE_DEFAULT,
            ),
            SettingRow.Action(
                id = "health.battery.action",
                action = SettingAction(
                    label = "允许后台运行（忽略电池优化）",
                    onClick = { requestIgnoreBatteryOptimizations(context) },
                ),
                visible = !health.ignoringBatteryOptimizations,
            ),
            SettingRow.Note(
                id = "health.rom.note",
                text = (romGuide.vendorLabel?.let { "本机是 $it 系统。" } ?: "") +
                    romGuide.instruction,
            ),
            SettingRow.Action(
                id = "health.details.action",
                action = SettingAction(
                    label = "打开系统应用详情（手动开自启动 / 后台运行）",
                    onClick = { openAppDetailsSettings(context) },
                ),
            ),
        ),
    )
}
