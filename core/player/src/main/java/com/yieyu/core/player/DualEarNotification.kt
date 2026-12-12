package com.yieyu.core.player

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.yieyu.core.domain.model.DualEarAction
import com.yieyu.core.domain.model.DualEarNotificationLogic
import com.yieyu.core.domain.model.EarSide
import com.yieyu.core.player.service.ChannelGuard
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 双耳前台通知：左右曲目与各自播停状态一行看清，
 * 动作 = 左耳播/停、左耳下一首、右耳播/停、右耳下一首、退出双耳。
 *
 * 为什么不用 MediaSession：双耳是两台播放器两个队列，一条会话
 * 只能表达一首歌的元数据/进度，硬塞会让锁屏/车机看到假状态。
 * 与现有通知体系一致的方式是普通通知 + 自己模块的显式广播
 * （同桌面小组件的 NotificationActionReceiver 口径），
 * 渠道经 [ChannelGuard] 建（规则 47），图标用模块自有通知图标。
 *
 * 通知挂在 [DualEarService] 前台服务上：双耳激活期间进程保活，
 * 锁屏/后台也能控制；退出双耳（或主播放器让路触发 stopAll）
 * 服务与通知一并清除。通知权限被关时系统不展示通知，
 * 页面内控制不受影响（界面如实说明）。
 */
object DualEarNotifications {
    const val NOTIFICATION_ID = 0xD0A1
    private const val CHANNEL_ID = "dual_ear"

    fun build(context: Context, state: DualEarState): Notification {
        ChannelGuard.ensure(
            context = context,
            channelId = CHANNEL_ID,
            name = "双耳双歌",
            importance = NotificationManager.IMPORTANCE_LOW,
            description = "双耳模式左右耳曲目与播控（无声）",
        )
        val content = DualEarNotificationLogic.content(
            left = state.left.toEarLine(),
            right = state.right.toEarLine(),
        )
        val launch = context.packageManager
            .getLaunchIntentForPackage(context.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val contentIntent = launch?.let {
            PendingIntent.getActivity(
                context,
                REQUEST_CONTENT,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_music_note)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content.bigText))
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
        contentIntent?.let { builder.setContentIntent(it) }
        builder.addAction(
            if (state.left.isPlaying) {
                R.drawable.ic_notification_pause
            } else {
                R.drawable.ic_notification_play
            },
            if (state.left.isPlaying) "左耳暂停" else "左耳播放",
            actionPendingIntent(context, DualEarAction.LEFT_TOGGLE),
        )
        builder.addAction(
            R.drawable.ic_notification_next,
            "左耳下一首",
            actionPendingIntent(context, DualEarAction.LEFT_NEXT),
        )
        builder.addAction(
            if (state.right.isPlaying) {
                R.drawable.ic_notification_pause
            } else {
                R.drawable.ic_notification_play
            },
            if (state.right.isPlaying) "右耳暂停" else "右耳播放",
            actionPendingIntent(context, DualEarAction.RIGHT_TOGGLE),
        )
        builder.addAction(
            R.drawable.ic_notification_next,
            "右耳下一首",
            actionPendingIntent(context, DualEarAction.RIGHT_NEXT),
        )
        builder.addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            "退出双耳",
            actionPendingIntent(context, DualEarAction.STOP_ALL),
        )
        return builder.build()
    }

    fun post(context: Context, state: DualEarState) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return
        manager.notify(NOTIFICATION_ID, build(context, state))
    }

    fun cancel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return
        manager.cancel(NOTIFICATION_ID)
    }

    private fun actionPendingIntent(
        context: Context,
        action: DualEarAction,
    ): PendingIntent = PendingIntent.getBroadcast(
        context,
        action.ordinal,
        Intent(context, DualEarActionReceiver::class.java)
            .setAction(action.action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private const val REQUEST_CONTENT = 0xD0A2
}

private fun EarState.toEarLine(): DualEarNotificationLogic.EarLine =
    DualEarNotificationLogic.EarLine(
        song = song,
        isPlaying = isPlaying,
        queueIndex = queueIndex,
        queueSize = queueSize,
        mode = mode,
    )

/**
 * 双耳前台服务：只负责把通知挂成前台通知保活进程，
 * 播放控制全在 [DualEarPlayer]（单例）。双耳激活时由播放器拉起，
 * stopAll 时停掉；服务被系统杀后不自恢复（START_NOT_STICKY），
 * 播放器下一次状态变化会重新拉起/重发通知。
 */
@AndroidEntryPoint
class DualEarService : Service() {

    @Inject
    lateinit var dualEar: DualEarPlayer

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 先前台化再判活：本服务只经 startForegroundService 拉起，
        // 5 秒内不 startForeground 就超时崩进程。拉起后用户立刻
        // 退出双耳（stopAll）时 state 已 inactive，旧实现直接
        // stopSelf 不前台化，正是这个崩法。
        val state = dualEar.state.value
        val notification = DualEarNotifications.build(this, state)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                DualEarNotifications.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(DualEarNotifications.NOTIFICATION_ID, notification)
        }
        if (!state.active) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }
}

/** 双耳通知动作入口（显式广播，exported=false） */
@AndroidEntryPoint
class DualEarActionReceiver : BroadcastReceiver() {

    @Inject
    lateinit var dualEar: DualEarPlayer

    override fun onReceive(context: Context, intent: Intent?) {
        val action = DualEarAction.fromAction(intent?.action) ?: return
        val side: EarSide? = action.side
        when {
            action == DualEarAction.STOP_ALL -> dualEar.stopAll()
            side == null -> Unit
            action.isNext -> dualEar.next(side)
            else -> dualEar.toggle(side)
        }
    }
}
