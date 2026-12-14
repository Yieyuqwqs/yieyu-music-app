package com.yieyu.core.domain

import com.yieyu.core.domain.repository.AudioEffectOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 音效参数归一化：持久化被写脏时回退安全值，绝不把 NaN/越界喂给 native。这里错了不报错、只是声音怪或静音，
 * 所以逐项钉住。 */
class AudioEffectOptionsTest {

    @Test
    fun `defaults are all effects off and gain unset`() {
        val options = AudioEffectOptions().normalized()
        assertEquals(false, options.eqEnabled)
        assertEquals(31, options.eqGainsDb.size)
        assertTrue(options.eqGainsDb.all { it == 0f })
        assertEquals(0, options.reverbPreset)
        assertEquals(0, options.surroundMode)
        assertEquals(false, options.vinylEnabled)
        assertEquals(0, options.hiresTarget)
        assertEquals(false, options.hrtfWanted)
        // 空气感默认关，强度默认一半（关时滑杆灰掉但值保留）
        assertEquals(false, options.airEnabled)
        assertEquals(0.5f, options.airAmount, 0.001f)
        // null = 从没存过，播放器据此从旧快照迁移，不能被归一化成 1.0 抹掉信号
        assertNull(options.masterGain)
    }

    @Test
    fun `eq gains padded truncated and clamped keeping preset headroom`() {
        val short = AudioEffectOptions(eqGainsDb = listOf(12.5f, Float.NaN, 99f)).normalized()
        assertEquals(31, short.eqGainsDb.size)
        // 内置预设最高 12.5dB，钳制必须放行，否则恢复曲线与选预设时不一样
        assertEquals(12.5f, short.eqGainsDb[0], 0.001f)
        assertEquals(0f, short.eqGainsDb[1], 0.001f)
        assertEquals(16f, short.eqGainsDb[2], 0.001f)
        assertEquals(0f, short.eqGainsDb[30], 0.001f)

        val long = AudioEffectOptions(eqGainsDb = List(40) { 1f }).normalized()
        assertEquals(31, long.eqGainsDb.size)
    }

    @Test
    fun `out of range and NaN values fall back safely`() {
        val options = AudioEffectOptions(
            reverbPreset = 99,
            reverbWet = Float.NaN,
            reverbDry = 5f,
            reverbWetGain = -1f,
            surroundMode = 9,
            surroundAmount = 2f,
            surroundSpeedHz = Float.POSITIVE_INFINITY,
            vinylAmount = -0.5f,
            hiresTarget = 500_000,
            masterGain = 0f,
        ).normalized()
        assertEquals(13, options.reverbPreset)
        assertEquals(0.35f, options.reverbWet, 0.001f)
        assertEquals(2f, options.reverbDry, 0.001f)
        assertEquals(0f, options.reverbWetGain, 0.001f)
        assertEquals(3, options.surroundMode)
        assertEquals(1f, options.surroundAmount, 0.001f)
        assertEquals(0.12f, options.surroundSpeedHz, 0.001f)
        assertEquals(0f, options.vinylAmount, 0.001f)
        // 只认 96k/192k 两档，任意正值会让 sink 打开失败
        assertEquals(0, options.hiresTarget)
        // 主增益 0 = 整首静音但进度照走，必须钳到下限
        assertEquals(0.1f, options.masterGain!!, 0.001f)
    }

    @Test
    fun `valid hires and blank names normalized`() {
        val options = AudioEffectOptions(
            hiresTarget = 192_000,
            eqPresetName = "  ",
            eqCustomName = "我的曲线",
            masterGain = Float.NaN,
        ).normalized()
        assertEquals(192_000, options.hiresTarget)
        assertNull(options.eqPresetName)
        assertEquals("我的曲线", options.eqCustomName)
        assertEquals(1f, options.masterGain!!, 0.001f)
    }

    @Test
    fun `vocal multiband headphone orbit values clamped`() {
        val options = AudioEffectOptions(
            vocalMode = 9,
            vocalStrength = Float.NaN,
            multibandPreset = 99,
            multibandGainDb = listOf(99f, -99f),
            multibandThresholdDb = listOf(10f, -99f, Float.NaN, -20f, -20f),
            multibandRatio = listOf(0f, 99f),
            multibandExciter = 2f,
            headphoneProfile = 999,
            headphoneStrength = -1f,
            crossfeedStrength = Float.POSITIVE_INFINITY,
            orbit8dSpeedHz = 0f,
            orbit8dStrength = 5f,
            declipStrength = Float.NaN,
            denoiseStrength = -3f,
        ).normalized()
        assertEquals(2, options.vocalMode)
        assertEquals(0.8f, options.vocalStrength, 0.001f)
        assertEquals(AudioEffectOptions.MULTIBAND_PRESET_CUSTOM, options.multibandPreset)
        // 四段恒 4 个：不足补默认、超出截断、逐段钳制
        assertEquals(listOf(12f, -12f, 0f, 0f), options.multibandGainDb)
        assertEquals(listOf(0f, -48f, 0f, -20f), options.multibandThresholdDb)
        assertEquals(listOf(1f, 20f, 1f, 1f), options.multibandRatio)
        assertEquals(1f, options.multibandExciter, 0.001f)
        assertEquals(AudioEffectOptions.MAX_HEADPHONE_PROFILE, options.headphoneProfile)
        assertEquals(0f, options.headphoneStrength, 0.001f)
        assertEquals(0f, options.crossfeedStrength, 0.001f)
        // 8D 速度有下限：0Hz 等于关掉旋转却还开着双耳渲染
        assertEquals(0.02f, options.orbit8dSpeedHz, 0.001f)
        assertEquals(1f, options.orbit8dStrength, 0.001f)
        assertEquals(0.7f, options.declipStrength, 0.001f)
        assertEquals(0f, options.denoiseStrength, 0.001f)
    }

    @Test
    fun `expander roomEq ir and personal hrtf clamped`() {
        val options = AudioEffectOptions(
            expanderMode = 7,
            expanderThresholdDb = 10f,
            expanderRatio = 0f,
            expanderAttackMs = 0f,
            expanderReleaseMs = 99_999f,
            roomEqProfileName = "  ",
            roomEqGainsDb = listOf(99f, -99f, Float.NaN),
            roomEqStrength = 2f,
            irSourceKind = 99,
            irSynthId = " ",
            irImportedId = "x".repeat(100),
            irImportedName = "我的 IR",
            personalHrtfHeadCircumferenceCm = 200f,
            personalHrtfEarHeightMm = Float.NaN,
            personalHrtfEarWidthMm = 1f,
            channelBalance = 5f,
            monoMode = 99,
            headTrackingSensitivity = Float.NaN,
            airAmount = Float.NaN,
        ).normalized()
        assertEquals(1, options.expanderMode)
        assertEquals(0f, options.expanderThresholdDb, 0.001f)
        assertEquals(1f, options.expanderRatio, 0.001f)
        assertEquals(0.1f, options.expanderAttackMs, 0.001f)
        assertEquals(1000f, options.expanderReleaseMs, 0.001f)
        assertNull(options.roomEqProfileName)
        // 房间校正提升封顶 +6 / 衰减 -12：脏数据也不能推过防爆线
        assertEquals(31, options.roomEqGainsDb.size)
        assertEquals(6f, options.roomEqGainsDb[0], 0.001f)
        assertEquals(-12f, options.roomEqGainsDb[1], 0.001f)
        assertEquals(0f, options.roomEqGainsDb[2], 0.001f)
        assertEquals(1f, options.roomEqStrength, 0.001f)
        assertEquals(AudioEffectOptions.IR_SOURCE_IMPORTED, options.irSourceKind)
        assertNull(options.irSynthId)
        assertEquals(64, options.irImportedId!!.length)
        assertEquals("我的 IR", options.irImportedName)
        assertEquals(65f, options.personalHrtfHeadCircumferenceCm, 0.001f)
        assertEquals(65f, options.personalHrtfEarHeightMm, 0.001f)
        assertEquals(24f, options.personalHrtfEarWidthMm, 0.001f)
        assertEquals(1f, options.channelBalance, 0.001f)
        assertEquals(3, options.monoMode)
        assertEquals(1f, options.headTrackingSensitivity, 0.001f)
        assertEquals(0.5f, options.airAmount, 0.001f)
        assertEquals(1f, AudioEffectOptions(airAmount = 9f).normalized().airAmount, 0.001f)
        assertEquals(0f, AudioEffectOptions(airAmount = -9f).normalized().airAmount, 0.001f)
    }

    @Test
    fun `master gain contract never zero or non finite`() {
        // 增益契约：gain<=0 / 非有限喂给 C 层会回退 1.0 或静音，归一化先兜住
        assertEquals(0.1f, AudioEffectOptions(masterGain = -2f).normalized().masterGain!!, 0.001f)
        assertEquals(
            1f,
            AudioEffectOptions(masterGain = Float.POSITIVE_INFINITY).normalized().masterGain!!,
            0.001f,
        )
        assertEquals(4f, AudioEffectOptions(masterGain = 99f).normalized().masterGain!!, 0.001f)
        assertEquals(1.5f, AudioEffectOptions(masterGain = 1.5f).normalized().masterGain!!, 0.001f)
    }

    @Test
    fun `normalized is idempotent`() {
        val dirty = AudioEffectOptions(
            eqGainsDb = listOf(99f, Float.NaN),
            reverbWet = Float.NaN,
            multibandRatio = listOf(0f),
            roomEqGainsDb = listOf(99f),
            masterGain = 0f,
            irImportedId = "x".repeat(100),
        )
        val once = dirty.normalized()
        assertEquals(once, once.normalized())
    }
}
