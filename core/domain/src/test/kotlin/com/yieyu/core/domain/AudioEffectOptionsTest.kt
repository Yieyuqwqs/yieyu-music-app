package com.yieyu.core.domain

import com.yieyu.core.domain.repository.AudioEffectOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 音效参数归一化：持久化被写脏时回退安全值，绝不把 NaN/越界喂给 native。
 * 这里错了不报错、只是声音怪或静音，所以逐项钉住。
 */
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
}
