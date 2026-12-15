package com.yieyu.core.player

import com.yieyu.core.domain.util.asBit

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

/** 双耳前台通知：左右曲目与各自播停状态一行看清，动作 = 左耳播/停、左耳下一首、右耳播/停、右耳下一首、
 * 退出双耳。 */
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
            listOf(
                R.drawable.ic_notification_play,
                R.drawable.ic_notification_pause,
            )[state.left.isPlaying.asBit()],
            listOf("左耳播放", "左耳暂停")[state.left.isPlaying.asBit()],
            actionPendingIntent(context, DualEarAction.LEFT_TOGGLE),
        )
        builder.addAction(
            R.drawable.ic_notification_next,
            "左耳下一首",
            actionPendingIntent(context, DualEarAction.LEFT_NEXT),
        )
        builder.addAction(
            listOf(
                R.drawable.ic_notification_play,
                R.drawable.ic_notification_pause,
            )[state.right.isPlaying.asBit()],
            listOf("右耳播放", "右耳暂停")[state.right.isPlaying.asBit()],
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

/** 双耳前台服务：只负责把通知挂成前台通知保活进程，播放控制全在 [DualEarPlayer]（单例）。 */
@AndroidEntryPoint
class DualEarService : Service() {

    @Inject
    lateinit var dualEar: DualEarPlayer

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 先前台化再判活：本服务只经 startForegroundService 拉起，
        // 5 秒内不 startForeground 就超时崩进程。
        val state = dualEar.state.value
        val notification = DualEarNotifications.build(this, state)
        Build.VERSION.SDK_INT.takeIf { it >= Build.VERSION_CODES.Q }
            ?.let {
                startForeground(
                    DualEarNotifications.NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } ?: startForeground(
            DualEarNotifications.NOTIFICATION_ID, notification,
        )
        state.takeUnless { it.active }?.let {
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
