package com.yieyu.core.domain

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.PlaybackOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackOptionsDataSaverTest {

    private val saver = PlaybackOptions(
        dataSaverEnabled = true,
        dataSaverQuality = AudioQuality.STANDARD,
    )

    @Test
    fun metered_capsToSaverQuality() {
        assertEquals(
            AudioQuality.STANDARD,
            saver.effectiveQuality(AudioQuality.FLAC, meteredNetwork = true),
        )
        assertTrue(saver.dataSaverActive(AudioQuality.FLAC, meteredNetwork = true))
    }

    @Test
    fun wifi_restoresUserQuality() {
        assertEquals(
            AudioQuality.FLAC,
            saver.effectiveQuality(AudioQuality.FLAC, meteredNetwork = false),
        )
        assertFalse(saver.dataSaverActive(AudioQuality.FLAC, meteredNetwork = false))
    }

    @Test
    fun disabled_neverCaps() {
        val off = saver.copy(dataSaverEnabled = false)
        assertEquals(
            AudioQuality.MASTER,
            off.effectiveQuality(AudioQuality.MASTER, meteredNetwork = true),
        )
        assertFalse(off.dataSaverActive(AudioQuality.MASTER, meteredNetwork = true))
    }

    @Test
    fun capNeverRaisesUserQuality() {
        // 上限设得比用户档位高：只封顶不抬升，用户选 128k 就还是 128k
        val highCap = saver.copy(dataSaverQuality = AudioQuality.FLAC)
        assertEquals(
            AudioQuality.STANDARD,
            highCap.effectiveQuality(AudioQuality.STANDARD, meteredNetwork = true),
        )
        assertFalse(highCap.dataSaverActive(AudioQuality.STANDARD, meteredNetwork = true))
    }

    @Test
    fun normalized_clampsDirtyPersistedValues() {
        val options = PlaybackOptions(
            speed = Float.NaN,
            pitchSemitones = 99,
            crossfadeMs = 999_999,
            loudnessTargetDb = Float.POSITIVE_INFINITY,
            hearingCapDb = 10f,
        ).normalized()
        assertEquals(1f, options.speed, 0.001f)
        assertEquals(6, options.pitchSemitones)
        assertEquals(12_000, options.crossfadeMs)
        // 响度目标非有限回退 -16 LUFS，不能把 NaN 增益喂给响度链
        assertEquals(-16f, options.loudnessTargetDb, 0.001f)
        // 听力上限钳到 0dB：脏数据不能把上限抬到满幅以上失效
        assertEquals(0f, options.hearingCapDb, 0.001f)

        val low = PlaybackOptions(
            speed = 0.1f,
            pitchSemitones = -99,
            crossfadeMs = -5,
            loudnessTargetDb = -30f,
            hearingCapDb = Float.NaN,
        ).normalized()
        assertEquals(0.5f, low.speed, 0.001f)
        assertEquals(-6, low.pitchSemitones)
        assertEquals(0, low.crossfadeMs)
        assertEquals(-20f, low.loudnessTargetDb, 0.001f)
        assertEquals(-6f, low.hearingCapDb, 0.001f)
        // 合法值原样保留，归一化幂等
        assertEquals(low, low.normalized())
    }

    @Test
    fun duckVolumePercent_defaultAndClamp() {
        assertEquals(20, PlaybackOptions().duckVolumePercent)
        assertEquals(0, PlaybackOptions(duckVolumePercent = -5)
            .normalized().duckVolumePercent)
        assertEquals(35, PlaybackOptions(duckVolumePercent = 35)
            .normalized().duckVolumePercent)
        assertEquals(100, PlaybackOptions(duckVolumePercent = 150)
            .normalized().duckVolumePercent)
    }
}
