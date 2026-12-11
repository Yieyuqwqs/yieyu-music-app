package com.yieyu.core.player.settings

import android.content.Context
import com.yieyu.core.domain.repository.AudioEffectOptions
import com.yieyu.core.domain.repository.AudioEffectSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 音效参数的 SharedPreferences 实现。
 *
 * 与 [PlaybackSettingsImpl] 同理用 SharedPreferences：读取发生在播放器
 * 初始化与每次调音 setter 的主路径上，要同步、零协程开销。
 * 独立一个 prefs 文件，不和播放选项混在一起，互不清掉对方的键。
 */
@Singleton
class AudioEffectSettingsImpl @Inject constructor(
    @ApplicationContext context: Context,
) : AudioEffectSettings {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun options(): AudioEffectOptions = AudioEffectOptions(
        eqEnabled = prefs.getBoolean(KEY_EQ_ENABLED, false),
        eqPresetName = prefs.getString(KEY_EQ_PRESET, null),
        eqCustomName = prefs.getString(KEY_EQ_CUSTOM, null),
        eqGainsDb = decodeGains(prefs.getString(KEY_EQ_GAINS, null)),
        reverbPreset = prefs.getInt(KEY_REVERB_PRESET, 0),
        reverbWet = prefs.getFloat(KEY_REVERB_WET, 0.35f),
        reverbDry = prefs.getFloat(KEY_REVERB_DRY, 1f),
        reverbWetGain = prefs.getFloat(KEY_REVERB_WET_GAIN, 0.84f),
        surroundMode = prefs.getInt(KEY_SURROUND_MODE, 0),
        surroundAmount = prefs.getFloat(KEY_SURROUND_AMOUNT, 0.35f),
        surroundSpeedHz = prefs.getFloat(KEY_SURROUND_SPEED, 0.12f),
        vinylEnabled = prefs.getBoolean(KEY_VINYL_ENABLED, false),
        vinylAmount = prefs.getFloat(KEY_VINYL_AMOUNT, 0.35f),
        vinylTube = prefs.getBoolean(KEY_VINYL_TUBE, true),
        vinylNoise = prefs.getBoolean(KEY_VINYL_NOISE, true),
        vinylWow = prefs.getBoolean(KEY_VINYL_WOW, true),
        vocalMode = prefs.getInt(KEY_VOCAL_MODE, 0),
        vocalStrength = prefs.getFloat(KEY_VOCAL_STRENGTH, 0.8f),
        hiresTarget = prefs.getInt(KEY_HIRES_TARGET, 0),
        hrtfWanted = prefs.getBoolean(KEY_HRTF_WANTED, false),
        // 没存过就保持 null：播放器据此从旧播放快照迁移主增益
        masterGain = if (prefs.contains(KEY_MASTER_GAIN)) {
            prefs.getFloat(KEY_MASTER_GAIN, 1f)
        } else {
            null
        },
    ).normalized()

    override fun update(options: AudioEffectOptions) {
        val safe = options.normalized()
        prefs.edit()
            .putBoolean(KEY_EQ_ENABLED, safe.eqEnabled)
            .putString(KEY_EQ_PRESET, safe.eqPresetName)
            .putString(KEY_EQ_CUSTOM, safe.eqCustomName)
            .putString(KEY_EQ_GAINS, safe.eqGainsDb.joinToString(","))
            .putInt(KEY_REVERB_PRESET, safe.reverbPreset)
            .putFloat(KEY_REVERB_WET, safe.reverbWet)
            .putFloat(KEY_REVERB_DRY, safe.reverbDry)
            .putFloat(KEY_REVERB_WET_GAIN, safe.reverbWetGain)
            .putInt(KEY_SURROUND_MODE, safe.surroundMode)
            .putFloat(KEY_SURROUND_AMOUNT, safe.surroundAmount)
            .putFloat(KEY_SURROUND_SPEED, safe.surroundSpeedHz)
            .putBoolean(KEY_VINYL_ENABLED, safe.vinylEnabled)
            .putFloat(KEY_VINYL_AMOUNT, safe.vinylAmount)
            .putBoolean(KEY_VINYL_TUBE, safe.vinylTube)
            .putBoolean(KEY_VINYL_NOISE, safe.vinylNoise)
            .putBoolean(KEY_VINYL_WOW, safe.vinylWow)
            .putInt(KEY_VOCAL_MODE, safe.vocalMode)
            .putFloat(KEY_VOCAL_STRENGTH, safe.vocalStrength)
            .putInt(KEY_HIRES_TARGET, safe.hiresTarget)
            .putBoolean(KEY_HRTF_WANTED, safe.hrtfWanted)
            .apply {
                // null 不写键：保留「从没存过」的迁移信号，别被一次无关调音抹掉
                // 跨模块 public 属性不能 smart cast，先落本地变量
                val masterGain = safe.masterGain
                if (masterGain != null) putFloat(KEY_MASTER_GAIN, masterGain)
            }
            .apply()
    }

    /** 31 段增益的逗号串解码：坏段回 0dB，段数不对由 normalized() 补齐/截断 */
    private fun decodeGains(raw: String?): List<Float> {
        if (raw.isNullOrBlank()) return List(AudioEffectOptions.EQ_BAND_COUNT) { 0f }
        return raw.split(',').map { it.trim().toFloatOrNull() ?: 0f }
    }

    private companion object {
        const val PREFS = "audio_effect_options"
        const val KEY_EQ_ENABLED = "eq_enabled"
        const val KEY_EQ_PRESET = "eq_preset_name"
        const val KEY_EQ_CUSTOM = "eq_custom_name"
        const val KEY_EQ_GAINS = "eq_gains_db"
        const val KEY_REVERB_PRESET = "reverb_preset"
        const val KEY_REVERB_WET = "reverb_wet"
        const val KEY_REVERB_DRY = "reverb_dry"
        const val KEY_REVERB_WET_GAIN = "reverb_wet_gain"
        const val KEY_SURROUND_MODE = "surround_mode"
        const val KEY_SURROUND_AMOUNT = "surround_amount"
        const val KEY_SURROUND_SPEED = "surround_speed_hz"
        const val KEY_VINYL_ENABLED = "vinyl_enabled"
        const val KEY_VINYL_AMOUNT = "vinyl_amount"
        const val KEY_VINYL_TUBE = "vinyl_tube"
        const val KEY_VINYL_NOISE = "vinyl_noise"
        const val KEY_VINYL_WOW = "vinyl_wow"
        const val KEY_VOCAL_MODE = "vocal_mode"
        const val KEY_VOCAL_STRENGTH = "vocal_strength"
        const val KEY_HIRES_TARGET = "hires_target"
        const val KEY_HRTF_WANTED = "hrtf_wanted"
        const val KEY_MASTER_GAIN = "master_gain"
    }
}
