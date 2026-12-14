package com.yieyu.core.player.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Notification
import android.content.Context
import android.os.Build

/** 通知渠道自愈：用户把渠道关成"无"以后，我们的通知就永远不显示了。 */
object ChannelGuard {

    /** 确保渠道存在（已存在则尊重用户设置，不假自愈） */
    fun ensure(
        context: Context,
        channelId: String,
        name: String,
        importance: Int,
        description: String,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return

        val existing = manager.getNotificationChannel(channelId)
        if (existing != null) {
            // 已存在（含被关成 NONE）：程序改不了 importance，同 ID 重建也恢复原设置。
            // 不做假自愈，尊重用户选择，用户去系统设置开。
            return
        }
        val channel = NotificationChannel(channelId, name, importance).apply {
            this.description = description
            setShowBadge(false)
            // 媒体通知只展示不打扰：无声、无震动、锁屏可见。
            // 只对新建渠道生效；已存在渠道的用户设置程序改不了，也不该改。
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    /** 当前渠道重要性；渠道不存在（还没播过歌）返回 null。设置页靠它如实展示「渠道被关低/关死」并引导用户去系统设置，
     * 而不是假装通知正常——程序改不了已存在渠道的 importance。 */
    fun importanceOf(context: Context, channelId: String): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return null
        return manager.getNotificationChannel(channelId)?.importance
    }

    /** 迁移后清掉旧渠道，避免系统设置里堆着几个同名「播放控制」让用户开错。只删明确退役的 ID；
     * 同 ID 软删除恢复设置的坑只在重建同 ID 时触发，退役 ID 永不再建，所以安全。 */
    fun deleteChannels(context: Context, channelIds: List<String>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        channelIds.forEach { runCatching { manager.deleteNotificationChannel(it) } }
    }
}
