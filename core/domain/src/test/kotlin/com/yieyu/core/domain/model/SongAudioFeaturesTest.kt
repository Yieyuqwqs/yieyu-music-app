package com.yieyu.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SongAudioFeaturesTest {

    @Test
    fun summaries_showValueAndConfidence() {
        val f = SongAudioFeatures(
            bpm = 127.6f, bpmConfidence = 0.82f,
            keyPc = 9, keyMinor = true, keyConfidence = 0.76f,
        )
        assertEquals("128 BPM · 置信 82%", f.bpmSummary)
        assertEquals("A 小调 · 置信 76%", f.keySummary)
    }

    @Test
    fun summaries_unknown_honest() {
        val f = SongAudioFeatures()
        assertFalse(f.hasBpm)
        assertFalse(f.hasKey)
        assertEquals("未知（节拍不明显）", f.bpmSummary)
        assertEquals("未知（调性不明显）", f.keySummary)
    }

    @Test
    fun usableGates_requireConfidence() {
        val strong = SongAudioFeatures(
            bpm = 180f, bpmConfidence = 0.9f,
            keyPc = 0, keyConfidence = 0.8f, analyzedSeconds = 60f,
        )
        assertTrue(strong.usableForPace)
        assertTrue(strong.usableForMood)
        val weak = strong.copy(bpmConfidence = 0.2f, keyConfidence = 0.2f)
        assertFalse(weak.usableForPace)
        assertFalse(weak.usableForMood)
    }
}
