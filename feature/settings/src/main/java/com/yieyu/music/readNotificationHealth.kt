package com.yieyu.music

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.yieyu.core.player.service.ChannelGuard
import com.yieyu.core.player.service.YieyuMediaNotificationProvider


internal fun readNotificationHealth(context: Context): NotificationHealth {
    val permissionGranted =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
    val manager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    return NotificationHealth(
        permissionGranted = permissionGranted,
        notificationsEnabled = manager?.areNotificationsEnabled() ?: false,
        channelImportance = ChannelGuard.importanceOf(
            context,
            YieyuMediaNotificationProvider.CHANNEL_ID,
        ),
        lockscreenVisibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager?.getNotificationChannel(
                YieyuMediaNotificationProvider.CHANNEL_ID,
            )?.lockscreenVisibility
        } else {
            null
        },
        ignoringBatteryOptimizations =
            power?.isIgnoringBatteryOptimizations(context.packageName) ?: false,
    )
}
