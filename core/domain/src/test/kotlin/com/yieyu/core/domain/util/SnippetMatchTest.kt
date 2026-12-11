package com.yieyu.core.domain.util

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 听歌识曲片段匹配单测：直接在指纹层验证偏移搜索——
 * 查询是参考曲某段的带噪副本（每帧翻转少量 bit 模拟麦克风退化），
 * 应定位到正确偏移且相似度过阈值；异曲片段应停在约 0.5 基线。
 */
class SnippetMatchTest {

    private fun reference(frames: Int = 12_000, seed: Int = 7): IntArray {
        val random = Random(seed)
        return IntArray(frames) { random.nextInt() }
    }

    /** 从参考 [start] 处切 [length] 帧，每帧翻转 [flips] 个 bit 模拟退化 */
    private fun noisySlice(
        reference: IntArray,
        start: Int,
        length: Int,
        flips: Int,
        seed: Int = 99,
    ): IntArray {
        val random = Random(seed)
        return IntArray(length) { i ->
            var value = reference[start + i]
            repeat(flips) { value = value xor (1 shl random.nextInt(32)) }
            value
        }
    }

    @Test
    fun matchSnippet_findsOffsetWithDegradation() {
        val ref = reference()
        // 10 秒片段约 860 帧；每帧翻 4 bit ≈ 相似度 0.875
        val query = noisySlice(ref, start = 5_000, length = 860, flips = 4)
        val match = AudioFingerprint.matchSnippet(query, ref)
        assertNotNull(match)
        assertTrue(
            "相似度应过识曲阈值，实际 ${match!!.similarity}",
            match.similarity >= AudioFingerprint.SNIPPET_MATCH_THRESHOLD,
        )
        // 偏移秒数 = 帧数 × hop/采样率，容差半秒
        val expectedSeconds = 5_000f * 128f / AudioFingerprint.SAMPLE_RATE
        assertEquals(expectedSeconds, match.offsetSeconds, 0.5f)
    }

    @Test
    fun matchSnippet_heavierDegradationStillAboveThreshold() {
        val ref = reference()
        // 每帧翻 10 bit ≈ 相似度 0.69（扬声器+房间的狠退化量级）
        val query = noisySlice(ref, start = 2_000, length = 860, flips = 10)
        val match = AudioFingerprint.matchSnippet(query, ref)
        assertNotNull(match)
        assertTrue(
            "狠退化仍应过阈值，实际 ${match!!.similarity}",
            match.similarity >= AudioFingerprint.SNIPPET_MATCH_THRESHOLD,
        )
    }

    @Test
    fun matchSnippet_differentSongStaysBelowThreshold() {
        val ref = reference(seed = 7)
        val other = reference(seed = 1234)
        val query = noisySlice(other, start = 3_000, length = 860, flips = 0)
        val match = AudioFingerprint.matchSnippet(query, ref)
        assertNotNull(match)
        assertTrue(
            "异曲应停在阈值下，实际 ${match!!.similarity}",
            match.similarity < AudioFingerprint.SNIPPET_MATCH_THRESHOLD,
        )
    }

    @Test
    fun matchSnippet_tooShortQueryNotJudged() {
        val ref = reference()
        val short = noisySlice(ref, start = 0, length = 100, flips = 0)
        assertNull(AudioFingerprint.matchSnippet(short, ref))
        assertNull(AudioFingerprint.matchSnippet(IntArray(860), IntArray(0)))
    }
}
