package com.yieyu.core.player.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Notification
import android.content.Context
import android.os.Build

/**
 * 通知渠道自愈：**用户把渠道关成"无"以后，我们的通知就永远不显示了**。
 *
 * ## 为什么需要（真实病象）
 * 真机上出现过"歌在放、通知栏却没有"——不是构建异常，也不是服务没起，
 * 而是渠道 importance 被降成 NONE（安卓 12+ 用户长按通知可以彻底关掉某个渠道，
 * 一旦关掉，代码里再 `createNotificationChannel` **不会**把它调回来，因为
 * 已存在渠道的 importance 只有用户能改）。
 *
 * 结果就是：代码、日志全部正常，通知栏里永远什么都没有。
 *
 * 注意：同 ID 删掉重建**不能**自愈——Android 对已删渠道是软删除，
 * 重建会恢复用户原来的设置（包括 NONE）。所以旧渠道被关死时只能一次性
 * 迁移到新 ID（见 Provider 的 CHANNEL_ID v2）；新渠道再被用户关掉就
 * 尊重用户选择，不再假报"已自愈"。
 */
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

    /**
     * 当前渠道重要性；渠道不存在（还没播过歌）返回 null。
     * 设置页靠它如实展示「渠道被关低/关死」并引导用户去系统设置，
     * 而不是假装通知正常——程序改不了已存在渠道的 importance。
     */
    fun importanceOf(context: Context, channelId: String): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return null
        return manager.getNotificationChannel(channelId)?.importance
    }

    /**
     * 迁移后清掉旧渠道，避免系统设置里堆着几个同名「播放控制」让用户开错。
     * 只删明确退役的 ID；同 ID 软删除恢复设置的坑只在重建同 ID 时触发，
     * 退役 ID 永不再建，所以安全。
     */
    fun deleteChannels(context: Context, channelIds: List<String>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        channelIds.forEach { runCatching { manager.deleteNotificationChannel(it) } }
    }
}
