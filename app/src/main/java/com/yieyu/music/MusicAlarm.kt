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
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.util.MusicAlarmMath
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.AndroidEntryPoint
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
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
 * 音乐闹钟：到时播放（当前队列 / 指定单曲 / 指定歌单），音量 smoothstep 渐强。
 *
 * 调度走 [AlarmManager.setAlarmClock]——系统闹钟通道，不需要
 * SCHEDULE_EXACT_ALARM 权限、息屏/Doze 也准时，代价是状态栏显示
 * 闹钟图标（这是系统对「真闹钟」的标记，如实接受）。贪睡重排走同一通道。
 *
 * 唤醒双路（谁先到谁播，[MusicAlarmPlayer] 去重防双响）：
 * 1. 全屏通知（fullScreenIntent）拉起 [MusicAlarmActivity]；
 *    Android 14+ 全屏通知权限可能被系统收回，设置页如实显示并引导。
 * 2. 接收器同时尝试 startForegroundService 拉起 [MusicAlarmService]；
 *    后台启动被系统拦时静默失败，靠第 1 路。
 * 两路都到不了（通知权限关 + 全屏权限关 + 后台被拦）时音乐不会响，
 * 设置页把这三个状态都摆出来，不假装「设了就一定响」。
 *
 * 选歌：指定单曲存歌曲快照（与歌单同口径，不只存 id），指定歌单存
 * 歌单 id+名字快照、到点从资料库取最新曲目。指定来源失效（歌单被删/
 * 已空/快照坏）如实通知并回退当前队列；指定曲播放失败由看守协程切到
 * 队列下一首并通知，绝不静默无声（队列组装逻辑在 [MusicAlarmMath]）。
 *
 * 贪睡：全屏页/闹钟通知可贪睡 5/10 分钟（可调、次数上限可调），
 * 暂停并以 setAlarmClock 重排；贪睡待触发期间它优先于常规排程，
 * 贪睡响后重复闹钟再排下一次。一次性闹钟响完即关，但贪睡链不受影响。
 *
 * 渐强走播放器的闹钟增益线（不落盘）：渐强途中进程被杀，音量自动
 * 回满，不会永久留在半路。没得播时不假装播放，通知如实报错。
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
    // ---- 选歌（sourceKind 决定下面哪组字段生效） ----
    val sourceKind: MusicAlarmMath.AlarmSourceKind =
        MusicAlarmMath.AlarmSourceKind.QUEUE,
    /** 指定单曲快照（sourceSong* 一组，选歌时整组写入） */
    val sourceSongId: String = "",
    val sourceSongTitle: String = "",
    val sourceSongArtist: String = "",
    val sourceSongAlbum: String = "",
    val sourceSongAlbumId: String = "",
    val sourceSongArtistId: String = "",
    val sourceSongCoverUrl: String = "",
    val sourceSongDurationMs: Long = 0L,
    /** 指定单曲来源平台枚举名（MusicPlatform.name）；空/未知回退网易云 */
    val sourceSongSource: String = "",
    val sourceSongPlatformAltId: String = "",
    /** 发行年份；-1 = 平台没给 */
    val sourceSongReleaseYear: Int = -1,
    /** 指定歌单：id 到点查资料库，名字快照供删除后如实报错/展示 */
    val sourcePlaylistId: String = "",
    val sourcePlaylistName: String = "",
    // ---- 贪睡 ----
    /** 贪睡时长（分钟，只认 5/10 两档，见 MusicAlarmMath） */
    val snoozeMinutes: Int = MusicAlarmMath.DEFAULT_SNOOZE_MINUTES,
    /** 贪睡次数上限；0 = 不许贪睡 */
    val snoozeMaxCount: Int = MusicAlarmMath.DEFAULT_SNOOZE_MAX_COUNT,
    /** 本轮已贪睡次数（常规触发时清零，停止/继续听时清零） */
    val snoozeCount: Int = 0,
    /** 贪睡待触发时刻 epoch ms；0 = 没有待触发的贪睡 */
    val snoozeTriggerAtMs: Long = 0L,
) {
    fun normalized(): MusicAlarmSettings = copy(
        hour = hour.coerceIn(0, 23),
        minute = minute.coerceIn(0, 59),
        repeatMask = repeatMask and 0b1111111,
        fadeSeconds = fadeSeconds.coerceIn(0, MusicAlarmMath.MAX_FADE_SECONDS),
        snoozeMinutes = MusicAlarmMath.clampSnoozeMinutes(snoozeMinutes),
        snoozeMaxCount = MusicAlarmMath.clampSnoozeMaxCount(snoozeMaxCount),
        snoozeCount = snoozeCount.coerceAtLeast(0),
        snoozeTriggerAtMs = snoozeTriggerAtMs.coerceAtLeast(0L),
        sourceSongDurationMs = sourceSongDurationMs.coerceAtLeast(0L),
    )

    /** 指定单曲快照还原；快照不完整返回 null（调用方走失效回退） */
    fun sourceSong(): Song? {
        if (sourceSongId.isBlank() || sourceSongTitle.isBlank()) return null
        return Song(
            id = sourceSongId,
            title = sourceSongTitle,
            artist = sourceSongArtist,
            album = sourceSongAlbum.takeIf { it.isNotBlank() },
            albumId = sourceSongAlbumId.takeIf { it.isNotBlank() },
            artistId = sourceSongArtistId.takeIf { it.isNotBlank() },
            coverUrl = sourceSongCoverUrl.takeIf { it.isNotBlank() },
            durationMs = sourceSongDurationMs,
            source = MusicPlatform.entries
                .firstOrNull { it.name == sourceSongSource }
                ?: MusicPlatform.NETEASE,
            platformAltId = sourceSongPlatformAltId.takeIf { it.isNotBlank() },
            releaseYear = sourceSongReleaseYear.takeIf { it > 0 },
        )
    }

    fun withSourceSong(song: Song): MusicAlarmSettings = copy(
        sourceKind = MusicAlarmMath.AlarmSourceKind.SONG,
        sourceSongId = song.id,
        sourceSongTitle = song.title,
        sourceSongArtist = song.artist,
        sourceSongAlbum = song.album.orEmpty(),
        sourceSongAlbumId = song.albumId.orEmpty(),
        sourceSongArtistId = song.artistId.orEmpty(),
        sourceSongCoverUrl = song.coverUrl.orEmpty(),
        sourceSongDurationMs = song.durationMs,
        sourceSongSource = song.source.name,
        sourceSongPlatformAltId = song.platformAltId.orEmpty(),
        sourceSongReleaseYear = song.releaseYear ?: -1,
    )

    val snoozeRemaining: Int
        get() = MusicAlarmMath.snoozeRemaining(snoozeCount, snoozeMaxCount)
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
                sourceKind = MusicAlarmMath.AlarmSourceKind.entries
                    .firstOrNull { it.name == p.getString("sourceKind", null) }
                    ?: MusicAlarmMath.AlarmSourceKind.QUEUE,
                sourceSongId = p.getString("sourceSongId", "").orEmpty(),
                sourceSongTitle = p.getString("sourceSongTitle", "").orEmpty(),
                sourceSongArtist = p.getString("sourceSongArtist", "").orEmpty(),
                sourceSongAlbum = p.getString("sourceSongAlbum", "").orEmpty(),
                sourceSongAlbumId = p.getString("sourceSongAlbumId", "").orEmpty(),
                sourceSongArtistId = p.getString("sourceSongArtistId", "").orEmpty(),
                sourceSongCoverUrl = p.getString("sourceSongCoverUrl", "").orEmpty(),
                sourceSongDurationMs = p.getLong("sourceSongDurationMs", 0L),
                sourceSongSource = p.getString("sourceSongSource", "").orEmpty(),
                sourceSongPlatformAltId =
                    p.getString("sourceSongPlatformAltId", "").orEmpty(),
                sourceSongReleaseYear = p.getInt("sourceSongReleaseYear", -1),
                sourcePlaylistId = p.getString("sourcePlaylistId", "").orEmpty(),
                sourcePlaylistName = p.getString("sourcePlaylistName", "").orEmpty(),
                snoozeMinutes = p.getInt(
                    "snoozeMinutes",
                    MusicAlarmMath.DEFAULT_SNOOZE_MINUTES,
                ),
                snoozeMaxCount = p.getInt(
                    "snoozeMaxCount",
                    MusicAlarmMath.DEFAULT_SNOOZE_MAX_COUNT,
                ),
                snoozeCount = p.getInt("snoozeCount", 0),
                snoozeTriggerAtMs = p.getLong("snoozeTriggerAtMs", 0L),
            ).normalized()
        }
    }

    // 接收器/设置页/备份恢复多线程改同一份：串行化防贪睡状态被旧快照覆盖
    @Synchronized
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
            ?.putString("sourceKind", next.sourceKind.name)
            ?.putString("sourceSongId", next.sourceSongId)
            ?.putString("sourceSongTitle", next.sourceSongTitle)
            ?.putString("sourceSongArtist", next.sourceSongArtist)
            ?.putString("sourceSongAlbum", next.sourceSongAlbum)
            ?.putString("sourceSongAlbumId", next.sourceSongAlbumId)
            ?.putString("sourceSongArtistId", next.sourceSongArtistId)
            ?.putString("sourceSongCoverUrl", next.sourceSongCoverUrl)
            ?.putLong("sourceSongDurationMs", next.sourceSongDurationMs)
            ?.putString("sourceSongSource", next.sourceSongSource)
            ?.putString("sourceSongPlatformAltId", next.sourceSongPlatformAltId)
            ?.putInt("sourceSongReleaseYear", next.sourceSongReleaseYear)
            ?.putString("sourcePlaylistId", next.sourcePlaylistId)
            ?.putString("sourcePlaylistName", next.sourcePlaylistName)
            ?.putInt("snoozeMinutes", next.snoozeMinutes)
            ?.putInt("snoozeMaxCount", next.snoozeMaxCount)
            ?.putInt("snoozeCount", next.snoozeCount)
            ?.putLong("snoozeTriggerAtMs", next.snoozeTriggerAtMs)
            ?.apply()
        return next
    }
}

object MusicAlarmScheduler {

    /**
     * 按当前设置排程（或取消）。返回排上的触发时刻，取消/失败返回 0。
     * 每次设置变化、闹钟响后、开机/改时区后都调它，幂等。
     * 待触发的贪睡优先于常规排程（同一 PendingIntent 只能挂一个闹钟，
     * 贪睡响后由接收器再排常规下一次）；贪睡已过期（关机错过）如实
     * 通知并清掉，再按常规排程走。
     */
    fun reschedule(context: Context): Long {
        MusicAlarmStore.init(context)
        var settings = MusicAlarmStore.settings.value
        if (settings.snoozeTriggerAtMs > 0L) {
            if (settings.snoozeTriggerAtMs > System.currentTimeMillis()) {
                return if (scheduleAt(context, settings.snoozeTriggerAtMs)) {
                    MusicAlarmStore.update(context) {
                        it.copy(nextTriggerAtMs = settings.snoozeTriggerAtMs)
                    }
                    settings.snoozeTriggerAtMs
                } else {
                    0L
                }
            }
            // 贪睡时刻已过却没响（关机/被系统清掉）：不假装还会响
            MusicAlarmStore.update(context) {
                it.copy(snoozeTriggerAtMs = 0L, snoozeCount = 0)
            }
            MusicAlarmNotifications.postError(
                context,
                "贪睡闹钟已错过（设备关机或闹钟被系统清除期间到点），" +
                    "本次贪睡已取消",
            )
            MusicAlarmNotifications.cancelSnooze(context)
            settings = MusicAlarmStore.settings.value
        }
        val alarmManager =
            context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                ?: return 0L
        if (!settings.enabled) {
            alarmManager.cancel(alarmPendingIntent(context))
            MusicAlarmStore.update(context) { it.copy(nextTriggerAtMs = 0L) }
            return 0L
        }
        val triggerAtMs = nextTriggerAtMs(settings, Calendar.getInstance())
        return if (scheduleAt(context, triggerAtMs)) {
            MusicAlarmStore.update(context) { it.copy(nextTriggerAtMs = triggerAtMs) }
            triggerAtMs
        } else {
            0L
        }
    }

    private fun scheduleAt(context: Context, triggerAtMs: Long): Boolean {
        val alarmManager =
            context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                ?: return false
        val showIntent = PendingIntent.getActivity(
            context,
            REQUEST_SHOW,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return runCatching {
            alarmManager.setAlarmClock(
                AlarmManager.AlarmClockInfo(triggerAtMs, showIntent),
                alarmPendingIntent(context),
            )
            true
        }.getOrDefault(false)
    }

    /**
     * 贪睡：停掉正在响的闹钟、按设置重排。返回 null = 已贪睡，
     * 返回字符串 = 没贪睡成的原因（达上限/排程失败），调用方如实展示；
     * 排程失败时不暂停音乐——宁可继续响也不能静默没闹钟。
     */
    fun snooze(context: Context, player: MusicPlayer): String? {
        MusicAlarmStore.init(context)
        val settings = MusicAlarmStore.settings.value
        val plan = MusicAlarmMath.snoozePlan(
            nowMs = System.currentTimeMillis(),
            snoozeCount = settings.snoozeCount,
            snoozeMaxCount = settings.snoozeMaxCount,
            snoozeMinutes = settings.snoozeMinutes,
        )
        if (!plan.allowed) return plan.reason
        if (!scheduleAt(context, plan.triggerAtMs)) {
            return "贪睡排程失败（系统闹钟通道拒绝），音乐继续播放"
        }
        MusicAlarmStore.update(context) {
            it.copy(
                snoozeCount = plan.nextCount,
                snoozeTriggerAtMs = plan.triggerAtMs,
                nextTriggerAtMs = plan.triggerAtMs,
            )
        }
        MusicAlarmPlayer.stop(player)
        MusicAlarmNotifications.cancel(context)
        MusicAlarmNotifications.postSnooze(
            context,
            triggerAtMs = plan.triggerAtMs,
            count = plan.nextCount,
            maxCount = settings.snoozeMaxCount,
        )
        return null
    }

    /** 取消待触发的贪睡，恢复常规排程（重复闹钟排下一次，一次性则无闹钟） */
    fun cancelSnooze(context: Context) {
        MusicAlarmStore.init(context)
        if (MusicAlarmStore.settings.value.snoozeTriggerAtMs == 0L) return
        MusicAlarmStore.update(context) {
            it.copy(snoozeTriggerAtMs = 0L, snoozeCount = 0)
        }
        MusicAlarmNotifications.cancelSnooze(context)
        reschedule(context)
    }

    /** 本轮闹钟结束（停止/继续听）：贪睡计数清零，待触发贪睡一并取消 */
    fun endCycle(context: Context) {
        MusicAlarmStore.init(context)
        val settings = MusicAlarmStore.settings.value
        if (settings.snoozeCount == 0 && settings.snoozeTriggerAtMs == 0L) return
        MusicAlarmStore.update(context) {
            it.copy(snoozeCount = 0, snoozeTriggerAtMs = 0L)
        }
        MusicAlarmNotifications.cancelSnooze(context)
        // 待触发贪睡占着闹钟通道时，取消后要把常规下一次补排上
        if (settings.snoozeTriggerAtMs > 0L) reschedule(context)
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
    const val ACTION_SNOOZE = "com.yieyu.action.music_alarm.SNOOZE"
    const val ACTION_SNOOZE_CANCEL = "com.yieyu.action.music_alarm.SNOOZE_CANCEL"
    const val ACTION_STOP = "com.yieyu.action.music_alarm.STOP"
    private const val REQUEST_ALARM = 0xA1A1
    private const val REQUEST_SHOW = 0xA1A2
}

/** 闹钟开播结果：[error] 非空 = 没播成；[note] 非空 = 播了但有回退要交代 */
data class AlarmStartOutcome(
    val error: String? = null,
    val note: String? = null,
)

/**
 * 闹钟播放+渐强的唯一执行者（单例去重）：全屏页与前台服务谁先到
 * 谁启动，另一路进来直接返回。渐强协程挂在进程级 scope 上，
 * 关掉全屏页不中断渐强；用户点「停止/贪睡」才取消并恢复音量因子。
 *
 * 失效看守：开播后盯播放状态一小段时间，指定曲/歌单曲目解析失败
 * 且播放器停住时切到队列下一首并通知；播放器自己自动跳过时也通知
 * 一次。用户确认起床（继续听）/停止/贪睡后看守撤掉，不抢控制权。
 */
object MusicAlarmPlayer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var fadeJob: Job? = null
    private var watchJob: Job? = null

    /** 上次成功开播时刻；null = 没有进行中的闹钟轮次（去重窗口未开） */
    @Volatile
    private var startedAtElapsedMs: Long? = null

    fun start(
        context: Context,
        player: MusicPlayer,
        library: LibraryRepository,
    ): AlarmStartOutcome {
        val now = SystemClock.elapsedRealtime()
        // 去重只看开播时间窗，不看 fadeJob 是否活着：fade=0（或很短）时
        // 渐强协程立刻结束，靠它存活去重会让后到的服务/全屏页重复开播
        if (startedAtElapsedMs?.let { now - it < DEDUPE_WINDOW_MS } == true) {
            return AlarmStartOutcome()
        }
        MusicAlarmStore.init(context)
        val settings = MusicAlarmStore.settings.value
        val state = player.state.value
        val playlistSongs = if (
            settings.sourceKind == MusicAlarmMath.AlarmSourceKind.PLAYLIST
        ) {
            library.snapshot.value.playlists
                .firstOrNull { it.id == settings.sourcePlaylistId }
                ?.songs.orEmpty()
        } else {
            emptyList()
        }
        val plan = MusicAlarmMath.resolveAlarmQueue(
            kind = settings.sourceKind,
            designatedSong = settings.sourceSong(),
            playlistSongs = playlistSongs,
            playlistName = settings.sourcePlaylistName,
            currentQueue = state.queue,
            currentIndex = state.index,
        )
        if (plan.queue.isEmpty()) {
            player.setAlarmFadeFactor(1f)
            return AlarmStartOutcome(error = plan.fallbackNote ?: "没有可播放的歌曲")
        }
        startedAtElapsedMs = now
        val fadeMs = settings.fadeSeconds * 1_000L
        player.setAlarmFadeFactor(MusicAlarmMath.fadeFactor(0L, fadeMs))
        val keepsCurrentQueue = plan.queue === state.queue
        if (keepsCurrentQueue) {
            // 当前队列（含指定来源失效回退）：从当前曲开头播；
            // seek 后 resume，解析/缓冲期间渐强照常走，
            // 歌真正出声时音量已爬到对应位置，不会突然满音量
            if (state.currentSong != null) player.seekTo(0L)
            player.resume()
        } else {
            // 指定单曲/歌单：整队换上从首曲播（setQueue 无 toggle 语义，
            // 指定曲恰好是当前曲也不会被误暂停）
            player.setQueue(plan.queue, plan.startIndex)
        }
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
        watchForFailure(context.applicationContext, player, plan.queue.size)
        return AlarmStartOutcome(note = plan.fallbackNote)
    }

    /**
     * 失效看守：只在开播后 [WATCH_WINDOW_MS] 内、且失败次数不超过
     * 队列长度时介入。判定「停住」= 有错误 + 无播放意图 + 没在缓冲，
     * 避免和播放器自己的自动跳过/重试打架；它已跳过时只通知不插手。
     */
    private fun watchForFailure(context: Context, player: MusicPlayer, queueSize: Int) {
        watchJob?.cancel()
        watchJob = scope.launch {
            val deadline = SystemClock.elapsedRealtime() + WATCH_WINDOW_MS
            var attempts = 0
            var skipNoted = false
            while (SystemClock.elapsedRealtime() < deadline) {
                delay(WATCH_TICK_MS)
                val state = player.state.value
                val error = state.error ?: continue
                if (state.isPlaying || state.isBuffering) continue
                if (error.contains("已跳过")) {
                    if (!skipNoted) {
                        skipNoted = true
                        MusicAlarmNotifications.postMessage(
                            context,
                            "音乐闹钟已换一首",
                            "$error，闹钟继续播放队列下一首",
                        )
                    }
                    continue
                }
                if (state.playWhenReady) continue
                // 真停住了：有下一首就切过去，没有就如实报错（不静默无声）
                attempts++
                val nextSong = state.queue.getOrNull(state.index + 1)
                if (nextSong != null && attempts <= queueSize) {
                    MusicAlarmNotifications.postMessage(
                        context,
                        "音乐闹钟已回退",
                        "「${state.currentSong?.title ?: "指定曲目"}」播放失败" +
                            "（$error），已切到队列下一首「${nextSong.title}」",
                    )
                    player.next()
                } else {
                    MusicAlarmNotifications.postError(
                        context,
                        "闹钟曲目播放失败：$error（队列里没有可回退的下一首）",
                    )
                    break
                }
            }
        }
    }

    /** 用户停止/贪睡闹钟：取消渐强与看守、音量因子回满、暂停播放 */
    fun stop(player: MusicPlayer) {
        fadeJob?.cancel()
        fadeJob = null
        watchJob?.cancel()
        watchJob = null
        // 本轮已由用户终结：关掉去重窗口，贪睡到点/下一次闹钟不被误挡
        startedAtElapsedMs = null
        player.setAlarmFadeFactor(1f)
        player.pause()
    }

    /** 用户确认起床继续听：渐强直接拉满、撤看守，音乐不停 */
    fun finishFade(player: MusicPlayer) {
        fadeJob?.cancel()
        fadeJob = null
        watchJob?.cancel()
        watchJob = null
        startedAtElapsedMs = null
        player.setAlarmFadeFactor(1f)
    }

    private const val FADE_TICK_MS = 100L
    private const val WATCH_TICK_MS = 1_000L
    private const val WATCH_WINDOW_MS = 90_000L

    /** 全屏页与服务几乎同时到时的去重窗口 */
    private const val DEDUPE_WINDOW_MS = 30_000L
}

@AndroidEntryPoint
class MusicAlarmReceiver : BroadcastReceiver() {

    @Inject
    lateinit var player: MusicPlayer

    @Inject
    lateinit var library: LibraryRepository

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            MusicAlarmScheduler.ACTION_FIRE -> fire(context)
            MusicAlarmScheduler.ACTION_SNOOZE -> {
                MusicAlarmScheduler.snooze(context, player)?.let { error ->
                    MusicAlarmNotifications.postError(context, error)
                }
            }
            MusicAlarmScheduler.ACTION_SNOOZE_CANCEL ->
                MusicAlarmScheduler.cancelSnooze(context)
            MusicAlarmScheduler.ACTION_STOP -> {
                MusicAlarmPlayer.stop(player)
                MusicAlarmScheduler.endCycle(context)
                MusicAlarmNotifications.cancel(context)
            }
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
        val now = System.currentTimeMillis()
        val snoozeDue = settings.snoozeTriggerAtMs in 1L..(now + SNOOZE_FIRE_TOLERANCE_MS)
        if (snoozeDue) {
            // 贪睡到点：先清待触发并把常规下一次补排上（重复闹钟），
            // 再开播——进程随后被杀也不会丢下一次。一次性闹钟此时
            // enabled 已是 false，贪睡链不看 enabled。
            MusicAlarmStore.update(context) { it.copy(snoozeTriggerAtMs = 0L) }
            MusicAlarmNotifications.cancelSnooze(context)
            MusicAlarmScheduler.reschedule(context)
        } else {
            if (!settings.enabled) return
            // 常规触发：新一轮，贪睡计数清零；一次性响完自动关，
            // 重复闹钟立刻排下一次（不等用户操作）
            if (settings.repeatMask == 0) {
                MusicAlarmStore.update(context) {
                    it.copy(enabled = false, nextTriggerAtMs = 0L, snoozeCount = 0)
                }
            } else {
                MusicAlarmStore.update(context) { it.copy(snoozeCount = 0) }
                MusicAlarmScheduler.reschedule(context)
            }
        }
        // 路 0：接收器进程里直接开播+渐强（去重保证只响一次）。
        // 即使下面两路都被系统拦，音乐也已开始；resume/setQueue 会拉起
        // PlaybackService 前台保活，渐强协程随进程存活。
        val outcome = MusicAlarmPlayer.start(context, player, library)
        if (outcome.error != null) {
            MusicAlarmNotifications.postError(context, outcome.error)
            return
        }
        outcome.note?.let {
            MusicAlarmNotifications.postMessage(context, "音乐闹钟已回退", it)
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

    private companion object {
        /** setAlarmClock 准时性容差：提前/迟到这段时间内都算贪睡到点 */
        const val SNOOZE_FIRE_TOLERANCE_MS = 90_000L
    }
}

@AndroidEntryPoint
class MusicAlarmService : Service() {

    @Inject
    lateinit var player: MusicPlayer

    @Inject
    lateinit var library: LibraryRepository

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
        val outcome = MusicAlarmPlayer.start(this, player, library)
        if (outcome.error != null) {
            MusicAlarmNotifications.postError(this, outcome.error)
        } else {
            outcome.note?.let {
                MusicAlarmNotifications.postMessage(this, "音乐闹钟已回退", it)
            }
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
    private const val SNOOZE_NOTIFICATION_ID = 0xA1A5
    private const val MESSAGE_NOTIFICATION_ID = 0xA1A6
    private const val CHANNEL_ID = "music_alarm"

    fun post(context: Context, player: MusicPlayer) {
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(manager)
        manager.notify(NOTIFICATION_ID, build(context, player))
    }

    fun postError(context: Context, message: String) =
        postMessage(context, "音乐闹钟没播成", message)

    fun postMessage(context: Context, title: String, message: String) {
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(manager)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .build()
        manager.notify(MESSAGE_NOTIFICATION_ID, notification)
    }

    /** 贪睡中通知：几点再响、第几次、可取消（不取消就真会再响） */
    fun postSnooze(context: Context, triggerAtMs: Long, count: Int, maxCount: Int) {
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(manager)
        val time = SimpleDateFormat("HH:mm", Locale.getDefault())
            .format(Date(triggerAtMs))
        val cancel = actionPendingIntent(
            context,
            MusicAlarmScheduler.ACTION_SNOOZE_CANCEL,
            REQUEST_SNOOZE_CANCEL,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("音乐闹钟贪睡中")
            .setContentText("$time 再响（第 $count/$maxCount 次贪睡）")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setWhen(triggerAtMs)
            .setShowWhen(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "取消贪睡",
                cancel,
            )
            .build()
        manager.notify(SNOOZE_NOTIFICATION_ID, notification)
    }

    fun build(context: Context, player: MusicPlayer): Notification {
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(manager)
        MusicAlarmStore.init(context)
        val settings = MusicAlarmStore.settings.value
        val fullScreen = PendingIntent.getActivity(
            context,
            0xA1A4,
            Intent(context, MusicAlarmActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val song = player.state.value.currentSong
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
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
        if (settings.snoozeRemaining > 0) {
            builder.addAction(
                android.R.drawable.ic_lock_idle_alarm,
                "贪睡 ${settings.snoozeMinutes} 分钟",
                actionPendingIntent(
                    context,
                    MusicAlarmScheduler.ACTION_SNOOZE,
                    REQUEST_SNOOZE,
                ),
            )
        }
        builder.addAction(
            android.R.drawable.ic_media_pause,
            "停止音乐",
            actionPendingIntent(
                context,
                MusicAlarmScheduler.ACTION_STOP,
                REQUEST_STOP,
            ),
        )
        return builder.build()
    }

    private fun actionPendingIntent(
        context: Context,
        action: String,
        requestCode: Int,
    ): PendingIntent = PendingIntent.getBroadcast(
        context,
        requestCode,
        Intent(context, MusicAlarmReceiver::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    fun cancel(context: Context) {
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(NOTIFICATION_ID)
    }

    fun cancelSnooze(context: Context) {
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(SNOOZE_NOTIFICATION_ID)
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

    private const val REQUEST_SNOOZE = 0xA1A7
    private const val REQUEST_SNOOZE_CANCEL = 0xA1A8
    private const val REQUEST_STOP = 0xA1A9
}

/**
 * 闹钟全屏页：锁屏上显示（showWhenLocked/turnScreenOn），
 * 三个大按钮——贪睡（暂停并重排）/ 停止（暂停+恢复音量）/
 * 继续听（渐强拉满）。纯原生 View：冷启动唤醒路径不值得为它拉 Compose。
 */
@AndroidEntryPoint
class MusicAlarmActivity : ComponentActivity() {

    @Inject
    lateinit var player: MusicPlayer

    @Inject
    lateinit var library: LibraryRepository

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
        val outcome = MusicAlarmPlayer.start(this, player, library)
        val song = player.state.value.currentSong
        MusicAlarmStore.init(this)
        val settings = MusicAlarmStore.settings.value
        val title = TextView(this).apply {
            text = "音乐闹钟"
            textSize = 32f
        }
        val subtitle = TextView(this).apply {
            text = outcome.error ?: outcome.note
                ?: song?.let { "${it.title} · ${it.artist}\n音量渐强中" }
                ?: "正在播放队列，音量渐强中"
            textSize = 18f
        }
        val snoozeButton = Button(this).apply {
            text = if (settings.snoozeRemaining > 0) {
                "贪睡 ${settings.snoozeMinutes} 分钟" +
                    "（还可 ${settings.snoozeRemaining} 次）"
            } else if (settings.snoozeMaxCount == 0) {
                "贪睡已关闭"
            } else {
                "已达贪睡上限（${settings.snoozeMaxCount} 次）"
            }
            isEnabled = settings.snoozeRemaining > 0
            setOnClickListener {
                val error = MusicAlarmScheduler.snooze(
                    this@MusicAlarmActivity,
                    player,
                )
                if (error == null) {
                    finish()
                } else {
                    subtitle.text = error
                    isEnabled = false
                }
            }
        }
        val stopButton = Button(this).apply {
            text = "停止音乐"
            setOnClickListener {
                MusicAlarmPlayer.stop(player)
                MusicAlarmScheduler.endCycle(this@MusicAlarmActivity)
                MusicAlarmNotifications.cancel(this@MusicAlarmActivity)
                finish()
            }
        }
        val keepButton = Button(this).apply {
            text = "继续听（音量拉满）"
            setOnClickListener {
                MusicAlarmPlayer.finishFade(player)
                MusicAlarmScheduler.endCycle(this@MusicAlarmActivity)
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
                addView(snoozeButton)
                addView(stopButton)
                addView(keepButton)
            },
        )
        if (outcome.error != null) {
            MusicAlarmNotifications.postError(this, outcome.error)
        }
    }
}

/**
 * 开机/更新/改时区后重排闹钟（含待触发贪睡）。系统广播要求 exported=true，
 * 与闹钟触发接收器分开：这个只重排程，不开播，别人伪造广播
 * 最多触发一次幂等重排，没有副作用面。
 */
class MusicAlarmBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        MusicAlarmScheduler.reschedule(context)
    }
}
