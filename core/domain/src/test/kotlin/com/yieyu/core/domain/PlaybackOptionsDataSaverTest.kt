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
}
