package com.yieyu.core.player.settings

import android.content.Context
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.domain.repository.AudioFocusConfig
import com.yieyu.core.domain.repository.CarLyricMode
import com.yieyu.core.domain.repository.FailurePolicy
import com.yieyu.core.domain.repository.FailureStep
import com.yieyu.core.domain.repository.PlaybackOptions
import com.yieyu.core.domain.repository.PlaybackSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 播放设置的 SharedPreferences 实现。
 *
 * 故意用 SharedPreferences 而不是 DataStore：这里只有几个开关/数值，读取发生在播放器主路径上
 * （每次 setQueue / recoverFromFailure），要的是**同步、零协程开销**。
 * 播放进度/队列那种结构化数据仍然走 DataStore（见 PlaybackStore）。
 */
@Singleton
class PlaybackSettingsImpl @Inject constructor(
    @ApplicationContext context: Context,
) : PlaybackSettings {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun options(): PlaybackOptions = PlaybackOptions(
        failurePolicy = storedFailurePolicy(),
        audioFocusConfig = AudioFocusConfig(
            behavior = runCatching {
                AudioFocusBehavior.valueOf(
                    prefs.getString(KEY_AUDIO_FOCUS, null) ?: AUDIO_FOCUS_DEFAULT,
                )
            }.getOrDefault(AudioFocusBehavior.PAUSE),
            pauseOnNoisy = prefs.getBoolean(KEY_PAUSE_ON_NOISY, true),
            duckPercent = prefs.getInt(
                KEY_DUCK_PERCENT,
                AudioFocusConfig.DEFAULT_DUCK_PERCENT,
            ),
        ),
        autoPlayOnStart = prefs.getBoolean(KEY_AUTO_PLAY, false),
        speed = prefs.getFloat(KEY_SPEED, 1f),
        pitchSemitones = prefs.getInt(KEY_PITCH, 0),
        hqStretch = prefs.getBoolean(KEY_HQ_STRETCH, false),
        crossfadeMs = prefs.getInt(KEY_CROSSFADE, 0),
        // 默认关（旧版口径）：预解析下一首会多打解析请求；用户在设置里开了才预解析
        gaplessEnabled = prefs.getBoolean(KEY_GAPLESS, false),
        loudnessEnabled = prefs.getBoolean(KEY_LOUDNESS, false),
        loudnessTargetDb = prefs.getFloat(KEY_LOUDNESS_TARGET, -16f),
        silenceTrimEnabled = prefs.getBoolean(KEY_SILENCE_TRIM, false),
        carLyricMode = runCatching {
            CarLyricMode.valueOf(prefs.getString(KEY_CAR_LYRIC_MODE, null) ?: CarLyricMode.OFF.name)
        }.getOrDefault(CarLyricMode.OFF),
        dataSaverEnabled = prefs.getBoolean(KEY_DATA_SAVER, false),
        hearingCapEnabled = prefs.getBoolean(KEY_HEARING_CAP, false),
        hearingCapDb = prefs.getFloat(KEY_HEARING_CAP_DB, -6f),
        podcastMode = prefs.getBoolean(KEY_PODCAST_MODE, false),
        podcastSkipSilence = prefs.getBoolean(KEY_PODCAST_SKIP_SILENCE, true),
        dataSaverQuality = runCatching {
            AudioQuality.valueOf(
                prefs.getString(KEY_DATA_SAVER_QUALITY, null) ?: AudioQuality.STANDARD.name,
            )
        }.getOrDefault(AudioQuality.STANDARD),
    ).normalized()

    override fun update(options: PlaybackOptions) {
        val safe = options.normalized()
        prefs.edit()
            .putBoolean(KEY_AUTO_SKIP, safe.autoSkipOnError)
            .putString(KEY_FAILURE_ORDER, safe.failurePolicy.orderToRaw())
            .putString(KEY_FAILURE_DISABLED, safe.failurePolicy.disabledToRaw())
            .putString(KEY_AUDIO_FOCUS, safe.audioFocusConfig.behavior.name)
            .putBoolean(KEY_PAUSE_ON_NOISY, safe.audioFocusConfig.pauseOnNoisy)
            .putInt(KEY_DUCK_PERCENT, safe.audioFocusConfig.duckPercent)
            .putBoolean(KEY_AUTO_PLAY, safe.autoPlayOnStart)
            .putFloat(KEY_SPEED, safe.speed)
            .putInt(KEY_PITCH, safe.pitchSemitones)
            .putBoolean(KEY_HQ_STRETCH, safe.hqStretch)
            .putInt(KEY_CROSSFADE, safe.crossfadeMs)
            .putBoolean(KEY_GAPLESS, safe.gaplessEnabled)
            .putBoolean(KEY_LOUDNESS, safe.loudnessEnabled)
            .putFloat(KEY_LOUDNESS_TARGET, safe.loudnessTargetDb)
            .putBoolean(KEY_SILENCE_TRIM, safe.silenceTrimEnabled)
            .putString(KEY_CAR_LYRIC_MODE, safe.carLyricMode.name)
            .putBoolean(KEY_HEARING_CAP, safe.hearingCapEnabled)
            .putFloat(KEY_HEARING_CAP_DB, safe.hearingCapDb)
            .putBoolean(KEY_PODCAST_MODE, safe.podcastMode)
            .putBoolean(KEY_PODCAST_SKIP_SILENCE, safe.podcastSkipSilence)
            .putBoolean(KEY_DATA_SAVER, safe.dataSaverEnabled)
            .putString(KEY_DATA_SAVER_QUALITY, safe.dataSaverQuality.name)
            .apply()
    }

    /**
     * 失败策略落盘读法：新键在就认新键；只有旧 auto_skip 键的存量
     * 用户，旧开关关 = 跳歌步关（其余步默认序全开），不悄悄改行为。
     */
    private fun storedFailurePolicy(): FailurePolicy {
        val orderRaw = prefs.getString(KEY_FAILURE_ORDER, null)
        val disabledRaw = prefs.getString(KEY_FAILURE_DISABLED, null)
        // 结构边界：新键从没写过才走旧键迁移，写过以新键为准
        if (orderRaw == null && disabledRaw == null) {
            return FailurePolicy(
                disabled = when {
                    prefs.getBoolean(KEY_AUTO_SKIP, true) -> emptySet()
                    else -> setOf(FailureStep.SKIP_SONG)
                },
            )
        }
        return FailurePolicy.parse(orderRaw, disabledRaw)
    }

    private companion object {
        const val PREFS = "playback_options"
        const val KEY_AUTO_SKIP = "auto_skip_on_error"
        const val KEY_FAILURE_ORDER = "failure_step_order"
        const val KEY_FAILURE_DISABLED = "failure_step_disabled"
        const val KEY_AUDIO_FOCUS = "audio_focus"
        const val KEY_PAUSE_ON_NOISY = "pause_on_noisy"
        const val KEY_DUCK_PERCENT = "duck_percent"
        const val KEY_AUTO_PLAY = "auto_play_on_start"
        const val KEY_SPEED = "speed"
        const val KEY_PITCH = "pitch_semitones"
        const val KEY_HQ_STRETCH = "hq_stretch"
        const val KEY_CROSSFADE = "crossfade_ms"
        const val KEY_GAPLESS = "gapless_enabled"
        const val KEY_LOUDNESS = "loudness_enabled"
        const val KEY_LOUDNESS_TARGET = "loudness_target_db"
        const val KEY_SILENCE_TRIM = "silence_trim_enabled"
        const val KEY_CAR_LYRIC_MODE = "car_lyric_mode"
        const val KEY_HEARING_CAP = "hearing_cap_enabled"
        const val KEY_HEARING_CAP_DB = "hearing_cap_db"
        const val KEY_PODCAST_MODE = "podcast_mode"
        const val KEY_PODCAST_SKIP_SILENCE = "podcast_skip_silence"
        const val KEY_DATA_SAVER = "data_saver_enabled"
        const val KEY_DATA_SAVER_QUALITY = "data_saver_quality"
        const val AUDIO_FOCUS_DEFAULT = "PAUSE"
    }
}
