package com.yieyu.core.player.settings

import android.content.Context
import com.yieyu.core.domain.repository.AudioEffectOptions
import com.yieyu.core.domain.repository.AudioEffectSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** 音效参数的 SharedPreferences 实现。 */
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
        multibandEnabled = prefs.getBoolean(KEY_MULTIBAND_ENABLED, false),
        multibandPreset = prefs.getInt(KEY_MULTIBAND_PRESET, 0),
        multibandGainDb = decodeFloatList(prefs.getString(KEY_MULTIBAND_GAINS, null), 0f),
        multibandThresholdDb = decodeFloatList(
            prefs.getString(KEY_MULTIBAND_THRESHOLDS, null), 0f,
        ),
        multibandRatio = decodeFloatList(prefs.getString(KEY_MULTIBAND_RATIOS, null), 1f),
        multibandExciter = prefs.getFloat(KEY_MULTIBAND_EXCITER, 0f),
        headphoneEqEnabled = prefs.getBoolean(KEY_HEADPHONE_ENABLED, false),
        headphoneProfile = prefs.getInt(KEY_HEADPHONE_PROFILE, 0),
        headphoneStrength = prefs.getFloat(KEY_HEADPHONE_STRENGTH, 1f),
        crossfeedStrength = prefs.getFloat(KEY_CROSSFEED_STRENGTH, 0f),
        orbit8dEnabled = prefs.getBoolean(KEY_ORBIT8D_ENABLED, false),
        orbit8dSpeedHz = prefs.getFloat(KEY_ORBIT8D_SPEED, 0.08f),
        orbit8dStrength = prefs.getFloat(KEY_ORBIT8D_STRENGTH, 0.8f),
        declipEnabled = prefs.getBoolean(KEY_DECLIP_ENABLED, false),
        declipStrength = prefs.getFloat(KEY_DECLIP_STRENGTH, 0.7f),
        denoiseEnabled = prefs.getBoolean(KEY_DENOISE_ENABLED, false),
        denoiseStrength = prefs.getFloat(KEY_DENOISE_STRENGTH, 0.5f),
        hiresTarget = prefs.getInt(KEY_HIRES_TARGET, 0),
        hrtfWanted = prefs.getBoolean(KEY_HRTF_WANTED, false),
        headTrackingWanted = prefs.getBoolean(KEY_HEAD_TRACKING_WANTED, false),
        headTrackingSensitivity = prefs.getFloat(KEY_HEAD_TRACKING_SENSITIVITY, 1f),
        personalHrtfEnabled = prefs.getBoolean(KEY_PERSONAL_HRTF_ENABLED, false),
        personalHrtfAbPersonal = prefs.getBoolean(KEY_PERSONAL_HRTF_AB_PERSONAL, true),
        personalHrtfHeadCircumferenceCm =
            prefs.getFloat(KEY_PERSONAL_HRTF_HEAD_CM, 57f),
        personalHrtfEarHeightMm = prefs.getFloat(KEY_PERSONAL_HRTF_EAR_HEIGHT_MM, 65f),
        personalHrtfEarWidthMm = prefs.getFloat(KEY_PERSONAL_HRTF_EAR_WIDTH_MM, 32f),
        // 没存过就保持 null：播放器据此从旧播放快照迁移主增益
        channelBalance = prefs.getFloat(KEY_CHANNEL_BALANCE, 0f),
        monoMode = prefs.getInt(KEY_MONO_MODE, 0),
        usbBitPerfectEnabled = prefs.getBoolean(KEY_USB_BIT_PERFECT, false),
        dopEnabled = prefs.getBoolean(KEY_DOP_ENABLED, false),
        expanderEnabled = prefs.getBoolean(KEY_EXPANDER_ENABLED, false),
        expanderMode = prefs.getInt(KEY_EXPANDER_MODE, 0),
        expanderThresholdDb = prefs.getFloat(KEY_EXPANDER_THRESHOLD, -24f),
        expanderRatio = prefs.getFloat(KEY_EXPANDER_RATIO, 2f),
        expanderAttackMs = prefs.getFloat(KEY_EXPANDER_ATTACK, 5f),
        expanderReleaseMs = prefs.getFloat(KEY_EXPANDER_RELEASE, 150f),
        airEnabled = prefs.getBoolean(KEY_AIR_ENABLED, false),
        airAmount = prefs.getFloat(KEY_AIR_AMOUNT, 0.5f),
        roomEqEnabled = prefs.getBoolean(KEY_ROOM_EQ_ENABLED, false),
        roomEqProfileName = prefs.getString(KEY_ROOM_EQ_PROFILE, null),
        roomEqGainsDb = decodeGains(prefs.getString(KEY_ROOM_EQ_GAINS, null)),
        roomEqStrength = prefs.getFloat(KEY_ROOM_EQ_STRENGTH, 1f),
        irSourceKind = prefs.getInt(KEY_IR_SOURCE_KIND, 0),
        irSynthId = prefs.getString(KEY_IR_SYNTH_ID, null),
        irImportedId = prefs.getString(KEY_IR_IMPORTED_ID, null),
        irImportedName = prefs.getString(KEY_IR_IMPORTED_NAME, null),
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
            .putBoolean(KEY_MULTIBAND_ENABLED, safe.multibandEnabled)
            .putInt(KEY_MULTIBAND_PRESET, safe.multibandPreset)
            .putString(KEY_MULTIBAND_GAINS, safe.multibandGainDb.joinToString(","))
            .putString(
                KEY_MULTIBAND_THRESHOLDS, safe.multibandThresholdDb.joinToString(","),
            )
            .putString(KEY_MULTIBAND_RATIOS, safe.multibandRatio.joinToString(","))
            .putFloat(KEY_MULTIBAND_EXCITER, safe.multibandExciter)
            .putBoolean(KEY_HEADPHONE_ENABLED, safe.headphoneEqEnabled)
            .putInt(KEY_HEADPHONE_PROFILE, safe.headphoneProfile)
            .putFloat(KEY_HEADPHONE_STRENGTH, safe.headphoneStrength)
            .putFloat(KEY_CROSSFEED_STRENGTH, safe.crossfeedStrength)
            .putBoolean(KEY_ORBIT8D_ENABLED, safe.orbit8dEnabled)
            .putFloat(KEY_ORBIT8D_SPEED, safe.orbit8dSpeedHz)
            .putFloat(KEY_ORBIT8D_STRENGTH, safe.orbit8dStrength)
            .putBoolean(KEY_DECLIP_ENABLED, safe.declipEnabled)
            .putFloat(KEY_DECLIP_STRENGTH, safe.declipStrength)
            .putBoolean(KEY_DENOISE_ENABLED, safe.denoiseEnabled)
            .putFloat(KEY_DENOISE_STRENGTH, safe.denoiseStrength)
            .putInt(KEY_HIRES_TARGET, safe.hiresTarget)
            .putBoolean(KEY_HRTF_WANTED, safe.hrtfWanted)
            .putBoolean(KEY_HEAD_TRACKING_WANTED, safe.headTrackingWanted)
            .putFloat(KEY_HEAD_TRACKING_SENSITIVITY, safe.headTrackingSensitivity)
            .putBoolean(KEY_PERSONAL_HRTF_ENABLED, safe.personalHrtfEnabled)
            .putBoolean(KEY_PERSONAL_HRTF_AB_PERSONAL, safe.personalHrtfAbPersonal)
            .putFloat(KEY_PERSONAL_HRTF_HEAD_CM, safe.personalHrtfHeadCircumferenceCm)
            .putFloat(KEY_PERSONAL_HRTF_EAR_HEIGHT_MM, safe.personalHrtfEarHeightMm)
            .putFloat(KEY_PERSONAL_HRTF_EAR_WIDTH_MM, safe.personalHrtfEarWidthMm)
            .putFloat(KEY_CHANNEL_BALANCE, safe.channelBalance)
            .putInt(KEY_MONO_MODE, safe.monoMode)
            .putBoolean(KEY_USB_BIT_PERFECT, safe.usbBitPerfectEnabled)
            .putBoolean(KEY_DOP_ENABLED, safe.dopEnabled)
            .putBoolean(KEY_EXPANDER_ENABLED, safe.expanderEnabled)
            .putInt(KEY_EXPANDER_MODE, safe.expanderMode)
            .putFloat(KEY_EXPANDER_THRESHOLD, safe.expanderThresholdDb)
            .putFloat(KEY_EXPANDER_RATIO, safe.expanderRatio)
            .putFloat(KEY_EXPANDER_ATTACK, safe.expanderAttackMs)
            .putFloat(KEY_EXPANDER_RELEASE, safe.expanderReleaseMs)
            .putBoolean(KEY_AIR_ENABLED, safe.airEnabled)
            .putFloat(KEY_AIR_AMOUNT, safe.airAmount)
            .putBoolean(KEY_ROOM_EQ_ENABLED, safe.roomEqEnabled)
            .putString(KEY_ROOM_EQ_PROFILE, safe.roomEqProfileName)
            .putString(KEY_ROOM_EQ_GAINS, safe.roomEqGainsDb.joinToString(","))
            .putFloat(KEY_ROOM_EQ_STRENGTH, safe.roomEqStrength)
            .putInt(KEY_IR_SOURCE_KIND, safe.irSourceKind)
            .putString(KEY_IR_SYNTH_ID, safe.irSynthId)
            .putString(KEY_IR_IMPORTED_ID, safe.irImportedId)
            .putString(KEY_IR_IMPORTED_NAME, safe.irImportedName)
            .apply {
                // null 不写键：保留「从没存过」的迁移信号，别被一次无关调音抹掉
                // 跨模块 public 属性不能 smart cast，先落本地变量
                val masterGain = safe.masterGain
                if (masterGain != null) putFloat(KEY_MASTER_GAIN, masterGain)
            }
            .apply()
    }

    /** 31 段增益的逗号串解码：坏段回 0dB，段数不对由 normalized() 补齐/截断 */
    private fun decodeGains(raw: String?): List<Float> =
        decodeFloatList(raw, 0f, AudioEffectOptions.EQ_BAND_COUNT)

    /** 逗号串 float 表解码：坏段回 [fallback]，段数由 normalized() 补齐/截断 */
    private fun decodeFloatList(
        raw: String?,
        fallback: Float,
        count: Int = AudioEffectOptions.MULTIBAND_BANDS,
    ): List<Float> {
        if (raw.isNullOrBlank()) return List(count) { fallback }
        return raw.split(',').map { it.trim().toFloatOrNull() ?: fallback }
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
        const val KEY_MULTIBAND_ENABLED = "multiband_enabled"
        const val KEY_MULTIBAND_PRESET = "multiband_preset"
        const val KEY_MULTIBAND_GAINS = "multiband_gain_db"
        const val KEY_MULTIBAND_THRESHOLDS = "multiband_threshold_db"
        const val KEY_MULTIBAND_RATIOS = "multiband_ratio"
        const val KEY_MULTIBAND_EXCITER = "multiband_exciter"
        const val KEY_HEADPHONE_ENABLED = "headphone_eq_enabled"
        const val KEY_HEADPHONE_PROFILE = "headphone_profile"
        const val KEY_HEADPHONE_STRENGTH = "headphone_strength"
        const val KEY_CROSSFEED_STRENGTH = "crossfeed_strength"
        const val KEY_ORBIT8D_ENABLED = "orbit8d_enabled"
        const val KEY_ORBIT8D_SPEED = "orbit8d_speed_hz"
        const val KEY_ORBIT8D_STRENGTH = "orbit8d_strength"
        const val KEY_DECLIP_ENABLED = "declip_enabled"
        const val KEY_DECLIP_STRENGTH = "declip_strength"
        const val KEY_DENOISE_ENABLED = "denoise_enabled"
        const val KEY_DENOISE_STRENGTH = "denoise_strength"
        const val KEY_HIRES_TARGET = "hires_target"
        const val KEY_HRTF_WANTED = "hrtf_wanted"
        const val KEY_HEAD_TRACKING_WANTED = "head_tracking_wanted"
        const val KEY_HEAD_TRACKING_SENSITIVITY = "head_tracking_sensitivity"
        const val KEY_PERSONAL_HRTF_ENABLED = "personal_hrtf_enabled"
        const val KEY_PERSONAL_HRTF_AB_PERSONAL = "personal_hrtf_ab_personal"
        const val KEY_PERSONAL_HRTF_HEAD_CM = "personal_hrtf_head_circumference_cm"
        const val KEY_PERSONAL_HRTF_EAR_HEIGHT_MM = "personal_hrtf_ear_height_mm"
        const val KEY_PERSONAL_HRTF_EAR_WIDTH_MM = "personal_hrtf_ear_width_mm"
        const val KEY_MASTER_GAIN = "master_gain"
        const val KEY_CHANNEL_BALANCE = "channel_balance"
        const val KEY_MONO_MODE = "mono_mode"
        const val KEY_USB_BIT_PERFECT = "usb_bit_perfect"
        const val KEY_DOP_ENABLED = "dop_enabled"
        const val KEY_EXPANDER_ENABLED = "expander_enabled"
        const val KEY_EXPANDER_MODE = "expander_mode"
        const val KEY_EXPANDER_THRESHOLD = "expander_threshold_db"
        const val KEY_EXPANDER_RATIO = "expander_ratio"
        const val KEY_EXPANDER_ATTACK = "expander_attack_ms"
        const val KEY_EXPANDER_RELEASE = "expander_release_ms"
        const val KEY_AIR_ENABLED = "air_enabled"
        const val KEY_AIR_AMOUNT = "air_amount"
        const val KEY_ROOM_EQ_ENABLED = "room_eq_enabled"
        const val KEY_ROOM_EQ_PROFILE = "room_eq_profile_name"
        const val KEY_ROOM_EQ_GAINS = "room_eq_gains_db"
        const val KEY_ROOM_EQ_STRENGTH = "room_eq_strength"
        const val KEY_IR_SOURCE_KIND = "ir_source_kind"
        const val KEY_IR_SYNTH_ID = "ir_synth_id"
        const val KEY_IR_IMPORTED_ID = "ir_imported_id"
        const val KEY_IR_IMPORTED_NAME = "ir_imported_name"
    }
}
