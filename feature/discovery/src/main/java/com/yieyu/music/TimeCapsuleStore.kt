package com.yieyu.music

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.yieyu.core.domain.model.TimeCapsule
import com.yieyu.core.domain.model.TimeCapsuleCodec
import com.yieyu.core.domain.model.TimeCapsules
import androidx.core.app.NotificationCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

/** 时间胶囊落盘与到期提醒。存储与听歌日记同构：SharedPreferences 一份文本（编解码在
 * domain [TimeCapsuleCodec]），进备份走 Extra 通道。 */
@Singleton
class TimeCapsuleStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _capsules = MutableStateFlow(
        TimeCapsuleCodec.decode(prefs.getString(KEY, null)),
    )
    val capsules: StateFlow<List<TimeCapsule>> = _capsules.asStateFlow()

    /** App 启动时调：重排程全部未到期胶囊，补发已到期未提醒的 */
    fun start() {
        val now = System.currentTimeMillis()
        _capsules.value.forEach { capsule ->
            capsule.isUnlocked(now).takeIf { it }
                ?.let {
                    capsule.notified.takeUnless { notified -> notified }
                        ?.let { notifyDue(context, capsule) }
                }
                ?: schedule(context, capsule)
        }
        markNotifiedDue(now)
    }

    fun add(capsule: TimeCapsule): Boolean {
        (_capsules.value.size >= TimeCapsules.MAX_CAPSULES).takeIf { it }?.let { _ -> return false }
        persist(_capsules.updateAndGet {
            TimeCapsules.sanitize(it + capsule)
        })
        schedule(context, capsule)
        return _capsules.value.any { it.id == capsule.id }
    }

    fun remove(id: String) {
        cancelSchedule(context, id)
        persist(_capsules.updateAndGet { list -> list.filterNot { it.id == id } })
    }

    /** 备份导出文本 */
    fun exportText(): String = TimeCapsuleCodec.encode(_capsules.value)

    /** 备份恢复：解码清洗后整体替换并重排程 */
    fun importText(text: String) {
        _capsules.value.forEach { cancelSchedule(context, it.id) }
        val decoded = TimeCapsuleCodec.decode(text)
        _capsules.value = decoded
        persist(decoded)
        val now = System.currentTimeMillis()
        decoded.filterNot { it.isUnlocked(now) }
            .forEach { schedule(context, it) }
    }

    /** 到期未提醒的标为已提醒（通知已发或横幅已展示都走这里去重） */
    fun markNotifiedDue(nowMs: Long = System.currentTimeMillis()) {
        val due = TimeCapsules.dueForReminder(_capsules.value, nowMs)
        due.isEmpty().takeIf { it }?.let { _ -> return }
        val dueIds = due.map { it.id }.toSet()
        persist(_capsules.updateAndGet { list ->
            list.map { capsule ->
                capsule.takeIf { it.id in dueIds }
                    ?.copy(notified = true) ?: capsule
            }
        })
    }

    private fun persist(capsules: List<TimeCapsule>) {
        prefs.edit().putString(KEY, TimeCapsuleCodec.encode(capsules)).apply()
    }

    companion object {
        const val PREFS = "time_capsules"
        const val KEY = "capsules_v1"
        const val EXTRA_CAPSULE_ID = "capsule_id"

        fun newId(): String = UUID.randomUUID().toString()

        /** 非精确窗口闹钟：到期时刻起一小时窗口内触发，免精确闹钟权限 */
        fun schedule(context: Context, capsule: TimeCapsule) {
            val alarm = context.getSystemService(Context.ALARM_SERVICE)
                as? AlarmManager ?: return
            runCatching {
                alarm.setWindow(
                    AlarmManager.RTC_WAKEUP,
                    capsule.unlockAtMs,
                    WINDOW_MS,
                    pendingIntent(context, capsule.id),
                )
            }
        }

        fun cancelSchedule(context: Context, capsuleId: String) {
            val alarm = context.getSystemService(Context.ALARM_SERVICE)
                as? AlarmManager ?: return
            runCatching { alarm.cancel(pendingIntent(context, capsuleId)) }
        }

        private fun pendingIntent(context: Context, capsuleId: String): PendingIntent {
            val intent = Intent(context, TimeCapsuleReceiver::class.java)
                .putExtra(EXTRA_CAPSULE_ID, capsuleId)
            return PendingIntent.getBroadcast(
                context,
                capsuleId.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /** 发到期通知；权限被关时系统静默不展示（胶囊页另有横幅兜底） */
        fun notifyDue(context: Context, capsule: TimeCapsule) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "时间胶囊",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply { description = "时间胶囊到期提醒" },
            )
            val openIntent = Intent().setClassName(context, "com.yieyu.music.MainActivity").apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val contentIntent = PendingIntent.getActivity(
                context,
                capsule.id.hashCode(),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("时间胶囊到期了")
                .setContentText(
                    "「${capsule.name}」里封存的 ${capsule.songs.size} 首歌可以打开了",
                )
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .build()
            runCatching {
                manager.notify(capsule.id.hashCode(), notification)
            }
        }

        /** 接收器/开机路径共用：读盘、补发到期通知、标已提醒、重排未到期 */
        fun refreshFromDisk(context: Context) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val capsules = TimeCapsuleCodec.decode(prefs.getString(KEY, null))
            val now = System.currentTimeMillis()
            var changed = false
            val updated = capsules.map { capsule ->
                when {
                    capsule.isUnlocked(now) && !capsule.notified -> {
                        notifyDue(context, capsule)
                        changed = true
                        capsule.copy(notified = true)
                    }
                    !capsule.isUnlocked(now) -> {
                        schedule(context, capsule)
                        capsule
                    }
                    else -> capsule
                }
            }
            changed.takeIf { it }?.let { _ ->
                prefs.edit()
                    .putString(KEY, TimeCapsuleCodec.encode(updated))
                    .apply()
            }
        }

        private const val CHANNEL_ID = "time_capsule"
        private const val WINDOW_MS = 60L * 60 * 1000
    }
}

/** 胶囊到期闹钟接收器（本应用 PendingIntent，exported=false） */
class TimeCapsuleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        TimeCapsuleStore.refreshFromDisk(context.applicationContext)
    }
}

/** 开机/更新/改时区后重排胶囊提醒（系统广播，exported=true） */
class TimeCapsuleBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        TimeCapsuleStore.refreshFromDisk(context.applicationContext)
    }
}
