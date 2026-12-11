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
 * 真机上出现过"歌在放、`ntf=0`、`nerr=-`"——不是构建异常，也不是服务没起，
 * 而是渠道 importance 被降成 NONE（安卓 12+ 用户长按通知可以彻底关掉某个渠道，
 * 一旦关掉，代码里再 `createNotificationChannel` **不会**把它调回来，因为
 * 已存在渠道的 importance 只有用户能改）。
 *
 * 结果就是：代码、自检、日志全部正常，通知栏里永远什么都没有。
 *
 * 注意：同 ID 删掉重建**不能**自愈——Android 对已删渠道是软删除，
 * 重建会恢复用户原来的设置（包括 NONE）。所以旧渠道被关死时只能一次性
 * 迁移到新 ID（见 Provider 的 CHANNEL_ID v2）；新渠道再被用户关掉就如实
 * 显示 ch=none，尊重用户选择，不再假报"已自愈"。
 *
 * 判读与决策分开：**决策是纯函数**（`shouldReset`），能在 JVM 单测里钉住，
 * 只有真正动手的 `apply` 才碰 Android API。
 */
object ChannelGuard {

    /** 渠道 exists 但 importance 被关成"无"→ 需要删掉重建 */
    fun shouldReset(existingImportance: Int?): Boolean =
        existingImportance != null && existingImportance == NotificationManager.IMPORTANCE_NONE

    /**
     * 确保渠道存在且**不是被关死的**。
     *
     * @return true = 这次做了自愈重建（调用方可以记进诊断）
     */
    fun ensure(
        context: Context,
        channelId: String,
        name: String,
        importance: Int,
        description: String,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return false

        val existing = manager.getNotificationChannel(channelId)
        if (existing != null) {
            // 已存在（含被关成 NONE）：程序改不了 importance，同 ID 重建也恢复原设置。
            // 不做假自愈，诊断行 ch=none 如实暴露，用户去系统设置开。
            return false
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
        return false
    }

    /** 渠道 importance 的一行缩写，给自检行用：hi/def/low/min/none/miss */
    fun label(importance: Int?): String = when (importance) {
        null -> "miss"
        NotificationManager.IMPORTANCE_NONE -> "none"
        NotificationManager.IMPORTANCE_MIN -> "min"
        NotificationManager.IMPORTANCE_LOW -> "low"
        NotificationManager.IMPORTANCE_DEFAULT -> "def"
        NotificationManager.IMPORTANCE_HIGH -> "hi"
        else -> "imp" + importance
    }

    /** 当前渠道 importance 的缩写（Android 8 以下恒为 miss） */
    fun currentLabel(context: Context, channelId: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return "old"
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return "miss"
        return label(manager.getNotificationChannel(channelId)?.importance)
    }

    /** 应用级通知总开关（关掉时任何通知都不会显示，且与渠道无关） */
    fun notificationsEnabled(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return false
        manager.areNotificationsEnabled()
    }.getOrDefault(false)
}
