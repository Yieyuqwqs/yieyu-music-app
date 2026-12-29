package com.yieyu.music

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import com.yieyu.core.domain.model.FocusLogic
import com.yieyu.core.domain.model.FocusRecord
import com.yieyu.core.domain.model.FocusSoundMode
import com.yieyu.core.domain.model.Song
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.domain.util.asBit
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Calendar
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 番茄专注界面状态 */
data class FocusState(
    val running: Boolean = false,
    val paused: Boolean = false,
    val plannedMinutes: Int = 25,
    val remainingMs: Long = 25 * 60_000L,
    val mode: FocusSoundMode = FocusSoundMode.WHITE_NOISE,
    /** 当前陪伴声音说明（如歌单名），界面如实显示在播什么 */
    val soundLabel: String = "",
    val records: List<FocusRecord> = emptyList(),
    /** 上次结束的一句话反馈（完成/提前结束），界面显示后可清 */
    val lastMessage: String? = null,
)

/** 番茄专注：25/45 分钟计时 + 专注歌单/本地合成噪声陪伴，结束暂停播放 + 通知 + 震动提醒，
 * 统计本地落盘。 */
@Singleton
class FocusController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val player: MusicPlayer,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var tickJob: Job? = null
    private var started = false

    // 会话计时账（elapsedRealtime 口径）
    private var plannedMs: Long = 0L
    private var accumulatedMs: Long = 0L
    private var segmentStartElapsedMs: Long = 0L

    private var noisePlayer: NoisePlayer? = null
    private var focusRequest: AudioFocusRequest? = null

    private val _state = MutableStateFlow(
        FocusState(
            plannedMinutes = prefs.getInt(KEY_LAST_MINUTES, 25)
                .takeIf { it in FocusLogic.DURATIONS_MINUTES } ?: 25,
            mode = runCatching {
                FocusSoundMode.valueOf(
                    prefs.getString(KEY_LAST_MODE, null)
                        ?: FocusSoundMode.WHITE_NOISE.name,
                )
            }.getOrDefault(FocusSoundMode.WHITE_NOISE),
            records = FocusLogic.decode(prefs.getString(KEY_RECORDS, null)),
        ),
    )
    val state: StateFlow<FocusState> = _state.asStateFlow()

    /** App 启动时调：恢复被进程回收打断的专注会话 */
    fun start() {
        started.takeIf { it }?.let { _ -> return }
        started = true
        val endAtWallMs = prefs.getLong(KEY_ACTIVE_END_AT, 0L)
        (endAtWallMs <= 0L).takeIf { it }?.let { _ -> return }
        val plannedMinutes = prefs.getInt(KEY_ACTIVE_MINUTES, 25)
        val mode = runCatching {
            FocusSoundMode.valueOf(prefs.getString(KEY_ACTIVE_MODE, null) ?: "")
        }.getOrDefault(FocusSoundMode.KEEP_CURRENT)
        val label = prefs.getString(KEY_ACTIVE_LABEL, "") ?: ""
        val nowWallMs = System.currentTimeMillis()
        plannedMs = plannedMinutes * 60_000L
        (nowWallMs >= endAtWallMs).takeIf { it }?.let { _ ->
            // 期间进程被杀且已过点：补记完成并提醒，不假装响过
            accumulatedMs = plannedMs
            _state.value = _state.value.copy(
                plannedMinutes = plannedMinutes,
                mode = mode,
                soundLabel = label,
            )
            finish(completed = true, restoredAfterDeath = true)
            return
        }
        accumulatedMs = (plannedMs - (endAtWallMs - nowWallMs)).coerceAtLeast(0L)
        segmentStartElapsedMs = SystemClock.elapsedRealtime()
        _state.value = _state.value.copy(
            running = true,
            paused = false,
            plannedMinutes = plannedMinutes,
            remainingMs = endAtWallMs - nowWallMs,
            mode = mode,
            soundLabel = label,
        )
        startSound(mode, songs = null, label = label, resumePlayback = true)
        startTicking()
    }

    /** 开始一次专注。[songs] 只在歌单模式用（界面选好的歌单/收藏）；歌单为空时拒绝开始并返回 false，
     * 界面提示先选歌单。 */
    fun startSession(
        minutes: Int,
        mode: FocusSoundMode,
        songs: List<Song>? = null,
        soundLabel: String = "",
    ): Boolean {
        _state.value.running.takeIf { it }?.let { _ -> return false }
        (minutes !in FocusLogic.DURATIONS_MINUTES).takeIf { it }?.let { _ -> return false }
        (mode == FocusSoundMode.PLAYLIST && songs.isNullOrEmpty()).takeIf { it }?.let { _ -> return false }
        plannedMs = minutes * 60_000L
        accumulatedMs = 0L
        segmentStartElapsedMs = SystemClock.elapsedRealtime()
        prefs.edit()
            .putInt(KEY_LAST_MINUTES, minutes)
            .putString(KEY_LAST_MODE, mode.name)
            .apply()
        _state.value = _state.value.copy(
            running = true,
            paused = false,
            plannedMinutes = minutes,
            remainingMs = plannedMs,
            mode = mode,
            soundLabel = soundLabel,
            lastMessage = null,
        )
        persistActive()
        startSound(mode, songs, soundLabel, resumePlayback = false)
        startTicking()
        return true
    }

    fun pause() {
        val current = _state.value
        (!current.running || current.paused).takeIf { it }?.let { _ -> return }
        accumulatedMs = focusedMsNow()
        tickJob?.cancel()
        noisePlayer?.pause()
        (current.mode == FocusSoundMode.PLAYLIST ||
            current.mode == FocusSoundMode.KEEP_CURRENT).takeIf { it }?.let { _ ->
            player.pause()
        }
        _state.value = current.copy(
            paused = true,
            remainingMs = (plannedMs - accumulatedMs).coerceAtLeast(0L),
        )
        // 暂停状态不写恢复点：进程被杀后不自动续一个暂停中的会话
        clearActive()
    }

    fun resume() {
        val current = _state.value
        (!current.running || !current.paused).takeIf { it }?.let { _ -> return }
        segmentStartElapsedMs = SystemClock.elapsedRealtime()
        _state.value = current.copy(paused = false)
        persistActive()
        when (current.mode) {
            FocusSoundMode.WHITE_NOISE,
            FocusSoundMode.PINK_NOISE,
            FocusSoundMode.BROWN_NOISE -> noisePlayer?.resume()
            FocusSoundMode.PLAYLIST,
            FocusSoundMode.KEEP_CURRENT -> player.resume()
        }
        startTicking()
    }

    /** 提前结束：实际专注时长照记（不抹掉），不算完成 */
    fun cancel() {
        _state.value.running.takeUnless { it }?.let { _ -> return }
        finish(completed = false, restoredAfterDeath = false)
    }

    /** 备份覆盖恢复：上次时长/陪伴声音 + 结算记录整体替换。正在专注时只换记录与下次档位，
     * 不打断当前会话的计时与声音（当前会话结束时照常往恢复后的记录里追加）。传 null 的项保留本机现值（旧备份没有这些字段）。 */
    fun applyBackup(
        minutes: Int?,
        mode: FocusSoundMode?,
        recordsText: String?,
    ) {
        val editor = prefs.edit()
        minutes?.takeIf { it in FocusLogic.DURATIONS_MINUTES }
            ?.let { editor.putInt(KEY_LAST_MINUTES, it) }
        mode?.let { editor.putString(KEY_LAST_MODE, it.name) }
        val records = recordsText?.let { FocusLogic.decode(it) }
        records?.let { editor.putString(KEY_RECORDS, FocusLogic.encode(it)) }
        editor.apply()
        val current = _state.value
        // 运行中锁定表：下标 = running asBit（0 可编辑 / 1 保持当前）
        val editableMinutes = minutes
            ?.takeIf { it in FocusLogic.DURATIONS_MINUTES }
            ?: current.plannedMinutes
        val runningBit = current.running.asBit()
        _state.value = current.copy(
            plannedMinutes = listOf(editableMinutes, current.plannedMinutes)[runningBit],
            remainingMs = listOf(
                editableMinutes * 60_000L,
                current.remainingMs,
            )[runningBit],
            mode = listOf(mode ?: current.mode, current.mode)[runningBit],
            records = records ?: current.records,
        )
    }

    fun consumeMessage() {
        _state.value = _state.value.copy(lastMessage = null)
    }

    private fun focusedMsNow(): Long {
        val current = _state.value
        (!current.running || current.paused).takeIf { it }?.let { _ -> return accumulatedMs }
        val segment = SystemClock.elapsedRealtime() - segmentStartElapsedMs
        return (accumulatedMs + segment).coerceIn(0L, plannedMs)
    }

    private fun startTicking() {
        tickJob?.cancel()
        tickJob = scope.launch {
            var remaining: Long
            do {
                val focused = focusedMsNow()
                remaining = (plannedMs - focused).coerceAtLeast(0L)
                _state.value = _state.value.copy(remainingMs = remaining)
                (remaining > 0L).takeIf { it }?.let { delay(TICK_MS) }
            } while (remaining > 0L)
            finish(completed = true, restoredAfterDeath = false)
        }
    }

    private fun finish(completed: Boolean, restoredAfterDeath: Boolean) {
        val current = _state.value
        val focused = plannedMs.takeIf { completed } ?: focusedMsNow()
        tickJob?.cancel()
        stopSound()
        (current.mode == FocusSoundMode.PLAYLIST ||
            current.mode == FocusSoundMode.KEEP_CURRENT).takeIf { it }?.let { _ ->
            player.pause()
        }
        clearActive()

        val nowWallMs = System.currentTimeMillis()
        val record = FocusRecord(
            dayStartMs = localDayStartMs(nowWallMs),
            plannedMinutes = current.plannedMinutes,
            focusedMs = focused,
            completed = completed,
            endedAtMs = nowWallMs,
        )
        val records = focused.takeIf { it > 0L }
            ?.let { FocusLogic.sanitize(current.records + record) }
            ?: current.records
        prefs.edit().putString(KEY_RECORDS, FocusLogic.encode(records)).apply()

        val message = when {
            completed && restoredAfterDeath ->
                "专注已完成（期间应用被关闭，已补记）"
            completed -> "专注完成，休息一下吧"
            else -> "已提前结束，这次专注 ${focused / 60_000L} 分钟已记录"
        }
        _state.value = current.copy(
            running = false,
            paused = false,
            remainingMs = current.plannedMinutes * 60_000L,
            records = records,
            lastMessage = message,
        )
        completed.takeIf { it }?.let { _ ->
            notifyFinished(current.plannedMinutes)
            vibratePattern()
        }
        plannedMs = 0L
        accumulatedMs = 0L
    }

    private fun startSound(
        mode: FocusSoundMode,
        songs: List<Song>?,
        label: String,
        resumePlayback: Boolean,
    ) {
        when (mode) {
            FocusSoundMode.PLAYLIST ->
                // setQueue 本身即起播；再 play(首曲) 在同曲时会 toggle 成暂停。
                // 进程恢复无歌单时队列还在就续播，没有就只计时（界面文案已说明）
                songs?.takeIf { it.isNotEmpty() }?.let { player.setQueue(it, 0) }
                    ?: resumePlayback.takeIf { it }?.let { player.resume() }
            FocusSoundMode.KEEP_CURRENT ->
                resumePlayback.takeIf { it }?.let { player.resume() }
            FocusSoundMode.WHITE_NOISE,
            FocusSoundMode.PINK_NOISE,
            FocusSoundMode.BROWN_NOISE -> {
                player.pause()
                requestAudioFocus()
                noisePlayer?.stop()
                noisePlayer = NoisePlayer(mode).also { it.start() }
            }
        }
    }

    private fun stopSound() {
        noisePlayer?.stop()
        noisePlayer = null
        abandonAudioFocus()
    }

    private fun persistActive() {
        val current = _state.value
        val remaining = (plannedMs - focusedMsNow()).coerceAtLeast(0L)
        prefs.edit()
            .putLong(KEY_ACTIVE_END_AT, System.currentTimeMillis() + remaining)
            .putInt(KEY_ACTIVE_MINUTES, current.plannedMinutes)
            .putString(KEY_ACTIVE_MODE, current.mode.name)
            .putString(KEY_ACTIVE_LABEL, current.soundLabel)
            .apply()
    }

    private fun clearActive() {
        prefs.edit().remove(KEY_ACTIVE_END_AT).apply()
    }

    private fun requestAudioFocus() {
        val audioManager =
            context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener { change ->
                (change == AudioManager.AUDIOFOCUS_LOSS ||
                    change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT).takeIf { it }?.let { _ ->
                    // 别的 App 抢走声音：专注暂停，不和它对响
                    scope.launch { pause() }
                }
            }
            .build()
        focusRequest = request
        runCatching { audioManager.requestAudioFocus(request) }
    }

    private fun abandonAudioFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        val audioManager =
            context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching { audioManager.abandonAudioFocusRequest(request) }
    }

    private fun notifyFinished(minutes: Int) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O).takeIf { it }?.let { _ ->
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "番茄专注",
                        NotificationManager.IMPORTANCE_HIGH,
                    ).apply { description = "专注结束提醒" },
                )
            }
            val intent = Intent().setClassName(context, "com.yieyu.music.MainActivity").apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("专注完成")
                .setContentText("$minutes 分钟专注结束，休息一下吧")
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_SOUND)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun vibratePattern() {
        runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE)
                    as? VibratorManager
                manager?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(
                VibrationEffect.createWaveform(
                    longArrayOf(0L, 200L, 120L, 200L, 120L, 320L),
                    -1,
                ),
            )
        }
    }

    private fun localDayStartMs(nowMs: Long): Long {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = nowMs
        calendar.set(Calendar.HOUR_OF_DAY, 0)
        calendar.set(Calendar.MINUTE, 0)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return calendar.timeInMillis
    }

    private companion object {
        const val PREFS = "focus_session"
        const val KEY_RECORDS = "records"
        const val KEY_LAST_MINUTES = "last_minutes"
        const val KEY_LAST_MODE = "last_mode"
        const val KEY_ACTIVE_END_AT = "active_end_at"
        const val KEY_ACTIVE_MINUTES = "active_minutes"
        const val KEY_ACTIVE_MODE = "active_mode"
        const val KEY_ACTIVE_LABEL = "active_label"
        const val CHANNEL_ID = "focus_timer"
        const val NOTIFICATION_ID = 0xF0C05
        const val TICK_MS = 250L
    }
}

/** 本地合成噪声播放器：白噪音（平坦）/ 粉噪音（Paul Kellet 滤波，低频更厚、听感柔和）/ 棕噪音（积分泄漏，
 * 像远处海浪/雨声底噪）。 */
private class NoisePlayer(private val mode: FocusSoundMode) {

    @Volatile
    private var running = false

    @Volatile
    private var paused = false

    private var thread: Thread? = null
    private var track: AudioTrack? = null

    fun start() {
        running.takeIf { it }?.let { _ -> return }
        running = true
        thread = Thread({ runLoop() }, "focus-noise").apply {
            isDaemon = true
            start()
        }
    }

    fun pause() {
        paused = true
        runCatching { track?.pause() }
    }

    fun resume() {
        paused = false
        runCatching { track?.play() }
    }

    fun stop() {
        running = false
        paused = false
        runCatching { track?.stop() }
        thread?.interrupt()
        thread = null
    }

    private fun runLoop() {
        val sampleRate = 44_100
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val audioTrack = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBuffer, sampleRate))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return
        track = audioTrack
        runCatching { audioTrack.play() }

        val random = Random(SystemClock.elapsedRealtime())
        val chunk = ShortArray(1_024)
        // 粉噪音滤波状态（Paul Kellet）
        var b0 = 0.0; var b1 = 0.0; var b2 = 0.0
        var b3 = 0.0; var b4 = 0.0; var b5 = 0.0; var b6 = 0.0
        // 棕噪音积分状态
        var brown = 0.0
        // 淡入增益（约 1.5 秒爬到目标）
        var gain = 0.0
        val targetGain = 0.2

        try {
            var written = 0
            while (running && written >= 0) {
                // 噪声线程暂停等待（非主线程）：park 不占 CPU，stop 时 interrupt 唤醒
                paused.takeIf { it }?.let { _ ->
                    java.util.concurrent.locks.LockSupport.parkNanos(120_000_000L)
                } ?: run {
                    for (i in chunk.indices) {
                        val white = random.nextDouble() * 2.0 - 1.0
                        val sample = when (mode) {
                            FocusSoundMode.PINK_NOISE -> {
                                b0 = 0.99886 * b0 + white * 0.0555179
                                b1 = 0.99332 * b1 + white * 0.0750759
                                b2 = 0.96900 * b2 + white * 0.1538520
                                b3 = 0.86650 * b3 + white * 0.3104856
                                b4 = 0.55000 * b4 + white * 0.5329522
                                b5 = -0.7616 * b5 - white * 0.0168980
                                val pink = b0 + b1 + b2 + b3 + b4 + b5 + b6 + white * 0.5362
                                b6 = white * 0.115926
                                pink * 0.11
                            }
                            FocusSoundMode.BROWN_NOISE -> {
                                brown = (brown + 0.02 * white) / 1.02
                                brown * 3.5
                            }
                            else -> white * 0.6
                        }
                        // gain 只经此式爬升且封顶 targetGain，无条件 minOf 同义
                        gain = minOf(targetGain, gain + targetGain / (sampleRate * 1.5))
                        chunk[i] = (sample * gain * Short.MAX_VALUE)
                            .roundToInt()
                            .coerceIn(-32_768, 32_767)
                            .toShort()
                    }
                    written = runCatching {
                        audioTrack.write(chunk, 0, chunk.size)
                    }.getOrDefault(-1)
                }
            }
        } catch (_: InterruptedException) {
            // stop() 中断：正常退出
        } finally {
            runCatching { audioTrack.stop() }
            runCatching { audioTrack.release() }
            (track === audioTrack).takeIf { it }?.let { _ -> track = null }
        }
    }
}
