package com.yieyu.core.player.settings

import android.content.Context
import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.domain.repository.PlaybackOptions
import com.yieyu.core.domain.repository.PlaybackSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 播放设置的 SharedPreferences 实现。
 *
 * 故意用 SharedPreferences 而不是 DataStore：这里只有三个开关，读取发生在播放器主路径上
 * （每次 setQueue / recoverFromFailure），要的是**同步、零协程开销**。
 * 播放进度/队列那种结构化数据仍然走 DataStore（见 PlaybackStore）。
 */
@Singleton
class PlaybackSettingsImpl @Inject constructor(
    @ApplicationContext context: Context,
) : PlaybackSettings {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun options(): PlaybackOptions = PlaybackOptions(
        autoSkipOnError = prefs.getBoolean(KEY_AUTO_SKIP, true),
        audioFocus = runCatching {
            AudioFocusBehavior.valueOf(prefs.getString(KEY_AUDIO_FOCUS, null) ?: AUDIO_FOCUS_DEFAULT)
        }.getOrDefault(AudioFocusBehavior.PAUSE),
        autoPlayOnStart = prefs.getBoolean(KEY_AUTO_PLAY, false),
    )

    override fun update(options: PlaybackOptions) {
        prefs.edit()
            .putBoolean(KEY_AUTO_SKIP, options.autoSkipOnError)
            .putString(KEY_AUDIO_FOCUS, options.audioFocus.name)
            .putBoolean(KEY_AUTO_PLAY, options.autoPlayOnStart)
            .apply()
    }

    private companion object {
        const val PREFS = "playback_options"
        const val KEY_AUTO_SKIP = "auto_skip_on_error"
        const val KEY_AUDIO_FOCUS = "audio_focus"
        const val KEY_AUTO_PLAY = "auto_play_on_start"
        const val AUDIO_FOCUS_DEFAULT = "PAUSE"
    }
}
