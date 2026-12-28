package com.yieyu.music

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import com.yieyu.core.player.service.YieyuMediaNotificationProvider


internal fun openChannelNotificationSettings(context: Context) {
    (Build.VERSION.SDK_INT < Build.VERSION_CODES.O).takeIf { it }?.let { _ ->
        openAppNotificationSettings(context)
        return
    }
    val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .putExtra(
            Settings.EXTRA_CHANNEL_ID,
            YieyuMediaNotificationProvider.CHANNEL_ID,
        )
    runCatching { context.startActivity(intent) }
        .onFailure { openAppNotificationSettings(context) }
}
