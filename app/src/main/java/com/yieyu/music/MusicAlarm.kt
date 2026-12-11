package com.yieyu.music

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yieyu.core.domain.util.MusicAlarmMath
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.AndroidEntryPoint
import java.util.Calendar
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 音乐闹钟：到时播放当前队列（从当前曲开头），音量按 smoothstep 渐强。
 *
 * 调度走 [AlarmManager.setAlarmClock]——系统闹钟通道，不需要
 * SCHEDULE_EXACT_ALARM 权限、息屏/Doze 也准时，代价是状态栏显示
 * 闹钟图标（这是系统对「真闹钟」的标记，如实接受）。
 *
 * 唤醒双路（谁先到谁播，[MusicAlarmPlayer] 去重防双响）：
 * 1. 全屏通知（fullScreenIntent）拉起 [MusicAlarmActivity]；
 *    Android 14+ 全屏通知权限可能被系统收回，设置页如实显示并引导。
 * 2. 接收器同时尝试 startForegroundService 拉起 [MusicAlarmService]；
 *    后台启动被系统拦时静默失败，靠第 1 路。
 * 两路都到不了（通知权限关 + 全屏权限关 + 后台被拦）时音乐不会响，
 * 设置页把这三个状态都摆出来，不假装「设了就一定响」。
 *
 * 渐强走播放器的闹钟增益线（不落盘）：渐强途中进程被杀，音量自动
 * 回满，不会永久留在半路。队列为空时不假装播放，通知如实报错。
 */
data class MusicAlarmSettings(
    val enabled: Boolean = false,
    val hour: Int = 7,
    val minute: Int = 0,
    /** bit0=周一 … bit6=周日；0=仅一次 */
    val repeatMask: Int = 0,
    val fadeSeconds: Int = 60,
    /** 下一次触发的 epoch ms；0=未排程（界面显示以它为准，不自己猜） */
    val nextTriggerAtMs: Long = 0L,
) {
    fun normalized(): MusicAlarmSettings = copy(
        hour = hour.coerceIn(0, 23),
        minute = minute.coerceIn(0, 59),
        repeatMask = repeatMask and 0b1111111,
        fadeSeconds = fadeSeconds.coerceIn(0, MusicAlarmMath.MAX_FADE_SECONDS),
    )
}

object MusicAlarmStore {
    private const val PREFS_NAME = "yieyu_music_alarm"

    private val _settings = MutableStateFlow(MusicAlarmSettings())
    val settings: StateFlow<MusicAlarmSettings> = _settings.asStateFlow()

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        synchronized(this) {
            if (prefs != null) return
            val p = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = p
            _settings.value = MusicAlarmSettings(
                enabled = p.getBoolean("enabled", false),
                hour = p.getInt("hour", 7),
                minute = p.getInt("minute", 0),
                repeatMask = p.getInt("repeatMask", 0),
                fadeSeconds = p.getInt("fadeSeconds", 60),
                nextTriggerAtMs = p.getLong("nextTriggerAtMs", 0L),
            ).normalized()
        }
    }

    fun update(
        context: Context,
        transform: (MusicAlarmSettings) -> MusicAlarmSettings,
    ): MusicAlarmSettings {
        init(context)
        val next = transform(_settings.value).normalized()
        _settings.value = next
        prefs?.edit()
            ?.putBoolean("enabled", next.enabled)
            ?.putInt("hour", next.hour)
            ?.putInt("minute", next.minute)
            ?.putInt("repeatMask", next.repeatMask)
            ?.putInt("fadeSeconds", next.fadeSeconds)
            ?.putLong("nextTriggerAtMs", next.nextTriggerAtMs)
            ?.apply()
        return next
    }
}

object MusicAlarmScheduler {

    /**
     * 按当前设置排程（或取消）。返回排上的触发时刻，取消/失败返回 0。
     * 每次设置变化、闹钟响后、开机/改时区后都调它，幂等。
     */
    fun reschedule(context: Context): Long {
        MusicAlarmStore.init(context)
        val settings = MusicAlarmStore.settings.value
        val alarmManager =
            context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                ?: return 0L
        val operation = alarmPendingIntent(context)
        if (!settings.enabled) {
            alarmManager.cancel(operation)
            MusicAlarmStore.update(context) { it.copy(nextTriggerAtMs = 0L) }
            return 0L
        }
        val triggerAtMs = nextTriggerAtMs(settings, Calendar.getInstance())
        val showIntent = PendingIntent.getActivity(
            context,
            REQUEST_SHOW,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return runCatching {
            alarmManager.setAlarmClock(
                AlarmManager.AlarmClockInfo(triggerAtMs, showIntent),
                operation,
            )
            MusicAlarmStore.update(context) { it.copy(nextTriggerAtMs = triggerAtMs) }
            triggerAtMs
        }.getOrDefault(0L)
    }

    /** 下一次触发时刻：纯逻辑算天数，Calendar 落地时区/夏令时 */
    internal fun nextTriggerAtMs(
        settings: MusicAlarmSettings,
        now: Calendar,
    ): Long {
        val dow = when (now.get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> 1
            Calendar.TUESDAY -> 2
            Calendar.WEDNESDAY -> 3
            Calendar.THURSDAY -> 4
            Calendar.FRIDAY -> 5
            Calendar.SATURDAY -> 6
            else -> 7
        }
        val daysAhead = MusicAlarmMath.nextTriggerDaysAheadExact(
            nowMinuteOfDay = now.get(Calendar.HOUR_OF_DAY) * 60 +
                now.get(Calendar.MINUTE),
            nowSecondOfMinute = now.get(Calendar.SECOND),
            nowDayOfWeek = dow,
            hour = settings.hour,
            minute = settings.minute,
            repeatMask = settings.repeatMask,
        )
        val target = (now.clone() as Calendar).apply {
            add(Calendar.DAY_OF_YEAR, daysAhead)
            set(Calendar.HOUR_OF_DAY, settings.hour)
            set(Calendar.MINUTE, settings.minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return target.timeInMillis
    }

    private fun alarmPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQUEST_ALARM,
            Intent(context, MusicAlarmReceiver::class.java)
                .setAction(ACTION_FIRE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    const val ACTION_FIRE = "com.yieyu.action.music_alarm.FIRE"
    private const val REQUEST_ALARM = 0xA1A1
    private const val REQUEST_SHOW = 0xA1A2
}

/**
 * 闹钟播放+渐强的唯一执行者（单例去重）：全屏页与前台服务谁先到
 * 谁启动，另一路进来直接返回。渐强协程挂在进程级 scope 上，
 * 关掉全屏页不中断渐强；用户点「停止」才取消并恢复音量因子。
 */
object MusicAlarmPlayer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var fadeJob: Job? = null

    @Volatile
    private var startedAtElapsedMs: Long = 0L

    /**
     * 开始闹钟播放。返回 null=已启动（或正在渐强中，重复调用去重），
     * 返回字符串=没播成的原因（队列为空等），调用方如实展示。
     */
    fun start(context: Context, player: MusicPlayer): String? {
        val now = SystemClock.elapsedRealtime()
        if (fadeJob?.isActive == true &&
            now - startedAtElapsedMs < DEDUPE_WINDOW_MS
        ) {
            return null
        }
        MusicAlarmStore.init(context)
        val settings = MusicAlarmStore.settings.value
        val state = player.state.value
        if (state.currentSong == null && state.queue.isEmpty()) {
            player.setAlarmFadeFactor(1f)
            return "队列为空，没有可播放的歌曲（先在 App 里选好队列再设闹钟）"
        }
        startedAtElapsedMs = now
        val fadeMs = settings.fadeSeconds * 1_000L
        player.setAlarmFadeFactor(MusicAlarmMath.fadeFactor(0L, fadeMs))
        // 从当前曲开头播；seek 后 resume，解析/缓冲期间渐强照常走，
        // 歌真正出声时音量已爬到对应位置，不会突然满音量
        if (state.currentSong != null) player.seekTo(0L)
        player.resume()
        fadeJob?.cancel()
        fadeJob = scope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            while (true) {
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                player.setAlarmFadeFactor(MusicAlarmMath.fadeFactor(elapsed, fadeMs))
                if (elapsed >= fadeMs) break
                delay(FADE_TICK_MS)
            }
            player.setAlarmFadeFactor(1f)
        }
        return null
    }

    /** 用户停止闹钟：取消渐强、音量因子回满、暂停播放 */
    fun stop(player: MusicPlayer) {
        fadeJob?.cancel()
        fadeJob = null
        player.setAlarmFadeFactor(1f)
        player.pause()
    }

    /** 用户确认起床继续听：渐强直接拉满，音乐不停 */
    fun finishFade(player: MusicPlayer) {
        fadeJob?.cancel()
        fadeJob = null
        player.setAlarmFadeFactor(1f)
    }

    private const val FADE_TICK_MS = 100L

    /** 全屏页与服务几乎同时到时的去重窗口 */
    private const val DEDUPE_WINDOW_MS = 30_000L
}

@AndroidEntryPoint
class MusicAlarmReceiver : BroadcastReceiver() {

    @Inject
    lateinit var player: MusicPlayer

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            MusicAlarmScheduler.ACTION_FIRE -> fire(context)
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            -> MusicAlarmScheduler.reschedule(context)
        }
    }

    private fun fire(context: Context) {
        MusicAlarmStore.init(context)
        val settings = MusicAlarmStore.settings.value
        if (!settings.enabled) return
        // 一次性闹钟响完自动关；重复闹钟立刻排下一次（不等用户操作，
        // 进程随后被杀也不会丢下一次）
        if (settings.repeatMask == 0) {
            MusicAlarmStore.update(context) {
                it.copy(enabled = false, nextTriggerAtMs = 0L)
            }
        } else {
            MusicAlarmScheduler.reschedule(context)
        }
        // 路 0：接收器进程里直接开播+渐强（去重保证只响一次）。
        // 即使下面两路都被系统拦，音乐也已开始；resume 会拉起
        // PlaybackService 前台保活，渐强协程随进程存活。
        val error = MusicAlarmPlayer.start(context, player)
        if (error != null) {
            MusicAlarmNotifications.postError(context, error)
            return
        }
        // 路 2：尝试前台服务（被后台启动限制拦时静默，靠全屏通知）
        runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, MusicAlarmService::class.java),
            )
        }
        // 路 1：全屏通知。服务若已起来会发同 ID 通知覆盖，不重复响铃
        // （通知本身无声，声音来自音乐播放）
        MusicAlarmNotifications.post(context, player)
    }
}

@AndroidEntryPoint
class MusicAlarmService : Service() {

    @Inject
    lateinit var player: MusicPlayer

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = MusicAlarmNotifications.build(this, player)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                MusicAlarmNotifications.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(MusicAlarmNotifications.NOTIFICATION_ID, notification)
        }
        val error = MusicAlarmPlayer.start(this, player)
        if (error != null) {
            MusicAlarmNotifications.postError(this, error)
        }
        // 渐强协程在 MusicAlarmPlayer 的进程级 scope 上，服务使命完成；
        // DETACH 保留通知（全屏意图还挂在上面），音乐由 PlaybackService 保活
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
        return START_NOT_STICKY
    }
}

object MusicAlarmNotifications {
    const val NOTIFICATION_ID = 0xA1A3
    private const val CHANNEL_ID = "music_alarm"

    fun post(context: Context, player: MusicPlayer) {
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(manager)
        manager.notify(NOTIFICATION_ID, build(context, player))
    }

    fun postError(context: Context, message: String) {
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(manager)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("音乐闹钟没播成")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    fun build(context: Context, player: MusicPlayer): Notification {
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(manager)
        val fullScreen = PendingIntent.getActivity(
            context,
            0xA1A4,
            Intent(context, MusicAlarmActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val song = player.state.value.currentSong
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("音乐闹钟")
            .setContentText(
                song?.let { "${it.title} · ${it.artist}（音量渐强中）" }
                    ?: "正在播放队列（音量渐强中）",
            )
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(fullScreen)
            .setFullScreenIntent(fullScreen, true)
            .build()
    }

    fun cancel(context: Context) {
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(NOTIFICATION_ID)
    }

    private fun ensureChannel(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "音乐闹钟",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "音乐闹钟到时全屏提醒（无铃声，声音来自音乐本身）"
                // 声音由音乐渐强承担，渠道本身静音，避免铃声+音乐叠响
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )
    }
}

/**
 * 闹钟全屏页：锁屏上显示（showWhenLocked/turnScreenOn），
 * 两个大按钮——停止（暂停+恢复音量）/ 继续听（渐强拉满）。
 * 纯原生 View：冷启动唤醒路径不值得为它拉 Compose。
 */
@AndroidEntryPoint
class MusicAlarmActivity : ComponentActivity() {

    @Inject
    lateinit var player: MusicPlayer

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        val error = MusicAlarmPlayer.start(this, player)
        val song = player.state.value.currentSong
        val title = TextView(this).apply {
            text = "音乐闹钟"
            textSize = 32f
        }
        val subtitle = TextView(this).apply {
            text = error ?: song?.let { "${it.title} · ${it.artist}\n音量渐强中" }
                ?: "正在播放队列，音量渐强中"
            textSize = 18f
        }
        val stopButton = Button(this).apply {
            text = "停止音乐"
            setOnClickListener {
                MusicAlarmPlayer.stop(player)
                MusicAlarmNotifications.cancel(this@MusicAlarmActivity)
                finish()
            }
        }
        val keepButton = Button(this).apply {
            text = "继续听（音量拉满）"
            setOnClickListener {
                MusicAlarmPlayer.finishFade(player)
                MusicAlarmNotifications.cancel(this@MusicAlarmActivity)
                finish()
            }
        }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(64, 160, 64, 64)
                addView(title)
                addView(subtitle)
                addView(stopButton)
                addView(keepButton)
            },
        )
        if (error != null) {
            MusicAlarmNotifications.postError(this, error)
        }
    }
}

/**
 * 开机/更新/改时区后重排闹钟。系统广播要求 exported=true，
 * 与闹钟触发接收器分开：这个只重排程，不开播，别人伪造广播
 * 最多触发一次幂等重排，没有副作用面。
 */
class MusicAlarmBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        MusicAlarmScheduler.reschedule(context)
    }
}
