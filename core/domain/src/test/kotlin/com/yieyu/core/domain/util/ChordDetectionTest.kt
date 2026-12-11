package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChordDetectionTest {

    /** 按音级造色度：目标音 1.0，其余铺 0.02 底噪（模拟泛音串扰） */
    private fun chroma(vararg pcs: Int): FloatArray {
        val c = FloatArray(12) { 0.02f }
        for (pc in pcs) c[pc] += 1f
        return c
    }

    @Test
    fun estimate_majorMinorSeventh() {
        assertEquals("C", ChordDetection.estimate(chroma(0, 4, 7))?.label)
        assertEquals("Am", ChordDetection.estimate(chroma(9, 0, 4))?.label)
        assertEquals("G7", ChordDetection.estimate(chroma(7, 11, 2, 5))?.label)
        assertEquals("Fmaj7", ChordDetection.estimate(chroma(5, 9, 0, 4))?.label)
        assertEquals("Dm7", ChordDetection.estimate(chroma(2, 5, 9, 0))?.label)
        assertEquals("Bdim", ChordDetection.estimate(chroma(11, 2, 5))?.label)
    }

    @Test
    fun estimate_clearChord_confidenceHigh() {
        val chord = ChordDetection.estimate(chroma(0, 4, 7))
        assertNotNull(chord)
        assertTrue(chord!!.confidence > 0.6f)
        assertTrue(chord.summary.contains("置信"))
    }

    @Test
    fun estimate_silenceSingleNoteFlat_unknownHonest() {
        assertNull(ChordDetection.estimate(FloatArray(12)))
        // 单音不成和弦：不硬凑
        assertNull(ChordDetection.estimate(chroma(0)))
        // 全平色度（噪声/打击乐）：判不了
        assertNull(ChordDetection.estimate(FloatArray(12) { 0.1f }))
        // 脏数据
        assertNull(ChordDetection.estimate(FloatArray(5)))
        assertNull(
            ChordDetection.estimate(
                FloatArray(12) { if (it == 0) Float.NaN else 0.5f },
            ),
        )
    }

    @Test
    fun tracker_requiresConfirmation_noFlicker() {
        val tracker = ChordTracker(confirmations = 2, unknownConfirmations = 3)
        val c = ChordDetection.Chord(0, ChordDetection.Quality.MAJOR, 0.8f)
        val g = ChordDetection.Chord(7, ChordDetection.Quality.MAJOR, 0.8f)
        assertEquals(c, tracker.update(c)) // 首个直接显示
        assertEquals(c, tracker.update(g)) // 新和弦一次不切换
        assertEquals(g, tracker.update(g)) // 连续两次切换
        // 未知要连续 3 次才清（乐句间隙不闪断）
        assertEquals(g, tracker.update(null))
        assertEquals(g, tracker.update(null))
        assertNull(tracker.update(null))
    }

    @Test
    fun tracker_sameChord_refreshesConfidence() {
        val tracker = ChordTracker()
        tracker.update(ChordDetection.Chord(0, ChordDetection.Quality.MAJOR, 0.5f))
        val refreshed = tracker.update(
            ChordDetection.Chord(0, ChordDetection.Quality.MAJOR, 0.9f),
        )
        assertEquals(0.9f, refreshed!!.confidence, 0.001f)
    }
}
