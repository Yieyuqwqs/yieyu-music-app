package com.yieyu.core.nativebridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯 JVM 逻辑测试：参数校验、歌词解码/分组、统计钳制、无 so 时的优雅降级。
 * 这些路径以前要么不校验（越界进 JNI），要么吞异常无法区分。
 */
class NativeBridgeLogicTest {

    // ---- NativeValidate ----

    @Test
    fun clampFinite_nanFallsBackToDefault() {
        assertEquals(0.35f, NativeValidate.clampFinite(Float.NaN, 0f, 1f, 0.35f), 0.001f)
        assertEquals(0.35f, NativeValidate.clampFinite(Float.POSITIVE_INFINITY, 0f, 1f, 0.35f), 0.001f)
        assertEquals(1f, NativeValidate.clampFinite(2f, 0f, 1f, 0.35f), 0.001f)
        assertEquals(0f, NativeValidate.clampFinite(-1f, 0f, 1f, 0.35f), 0.001f)
    }

    @Test
    fun sanitizeGains31_emptyMeansZero() {
        val zeros = NativeValidate.sanitizeGains31(FloatArray(0))
        assertEquals(31, zeros.size)
        assertTrue(zeros.all { it == 0f })
        val sanitized = NativeValidate.sanitizeGains31(
            floatArrayOf(Float.NaN, 100f, -100f, 6f),
        )
        assertEquals(0f, sanitized[0], 0.001f)
        assertEquals(48f, sanitized[1], 0.001f)
        assertEquals(-48f, sanitized[2], 0.001f)
        assertEquals(6f, sanitized[3], 0.001f)
        assertEquals(0f, sanitized[30], 0.001f)
    }

    @Test
    fun rangeWithinWindow_rejectsOverflowAndOutsideWindow() {
        val buffer = ByteBuffer.allocateDirect(64).order(ByteOrder.LITTLE_ENDIAN)
        buffer.position(8)
        buffer.limit(56)
        assertTrue(NativeValidate.rangeWithinWindow(buffer, 8, 48))
        assertFalse(NativeValidate.rangeWithinWindow(buffer, 0, 8))
        assertFalse(NativeValidate.rangeWithinWindow(buffer, 8, 49))
        assertFalse(NativeValidate.rangeWithinWindow(buffer, -4, 8))
        assertFalse(NativeValidate.rangeWithinWindow(buffer, 8, -1))
        assertFalse(
            NativeValidate.rangeWithinWindow(buffer, Int.MAX_VALUE, Int.MAX_VALUE),
        )
    }

    @Test
    fun windowBuffer_slicesFromPosition() {
        val buffer = ByteBuffer.allocateDirect(16).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 16) buffer.put(i, i.toByte())
        buffer.position(4)
        val window = NativeValidate.windowBuffer(buffer, 8)
        assertTrue(window.isDirect)
        assertEquals(ByteOrder.LITTLE_ENDIAN, window.order())
        assertEquals(0, window.position())
        assertEquals(4, window.get(0).toInt())
        assertEquals(11, window.get(7).toInt())
        // position=0 时原样返回，零分配
        buffer.position(0)
        assertTrue(NativeValidate.windowBuffer(buffer, 8) === buffer)
    }

    @Test
    fun isUsableBuffer_rejectsBigEndianAndHeap() {
        val directLe = ByteBuffer.allocateDirect(16).order(ByteOrder.LITTLE_ENDIAN)
        val directBe = ByteBuffer.allocateDirect(16).order(ByteOrder.BIG_ENDIAN)
        val heapLe = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue(NativeValidate.isUsableBuffer(directLe, writable = true))
        assertFalse(NativeValidate.isUsableBuffer(directBe, writable = false))
        assertFalse(NativeValidate.isUsableBuffer(heapLe, writable = false))
        assertFalse(
            NativeValidate.isUsableBuffer(directLe.asReadOnlyBuffer(), writable = true),
        )
    }

    @Test
    fun listenerValidation() {
        assertFalse(NativeValidate.isValidListener(FloatArray(8)))
        assertTrue(NativeValidate.isValidListener(FloatArray(9)))
        assertFalse(NativeValidate.isValidListener(FloatArray(9) { Float.NaN }))
    }

    // ---- NativeAudioBridge 入口校验（无 so 时也应安全无操作） ----

    @Test
    fun audioBridge_invalidLengthIsRejected() {
        val pcm = ShortArray(8) { 1000 }
        NativeAudioBridge.applyGain(pcm, pcm.size + 1, 2f)
        NativeAudioBridge.applyGain(pcm, 0, 2f)
        NativeAudioBridge.applyGain(pcm, -1, 2f)
        NativeAudioBridge.applyGainSoft(pcm, 8, Float.NaN)
        assertTrue(pcm.all { it == 1000.toShort() })
        assertEquals(0, NativeAudioBridge.spectrum(pcm, 99, 1, FloatArray(32)))
        assertEquals(0, NativeAudioBridge.spectrum(pcm, 8, 0, FloatArray(32)))
        assertEquals(0, NativeAudioBridge.spectrum(pcm, 7, 2, FloatArray(32)))
        assertEquals(0f, NativeAudioBridge.peakLevel(pcm, 99, 1), 0.001f)
    }

    @Test
    fun sanitizeBinCount_clearsTailAndRejectsOverflow() {
        val bins = FloatArray(8) { 9f }
        assertEquals(3, NativeAudioBridge.sanitizeBinCount(3, bins))
        assertEquals(9f, bins[2], 0.001f)
        assertEquals(0f, bins[3], 0.001f)
        assertEquals(0, NativeAudioBridge.sanitizeBinCount(99, bins))
        assertTrue(bins.all { it == 0f })
    }

    // ---- 无 so 时各门面构造不抛、入口安全失败 ----

    @Test
    fun facades_degradeGracefullyWithoutNativeLib() {
        if (NativeAudioBridge.isAvailable) return
        val buffer = ByteBuffer.allocateDirect(64).order(ByteOrder.LITTLE_ENDIAN)
        NativeHires(44_100, 2, 96_000).use { hires ->
            assertFalse(hires.isReady)
            assertEquals(0, hires.process(buffer, 16, buffer, 16))
            assertEquals(0, hires.maxFrames(16))
        }
        // 参数非法同样不抛
        NativeHires(0, 0, -1).use { assertFalse(it.isReady) }
        NativeHires(44_100, 2, 44_100).use { assertFalse(it.isReady) }
        NativeEq31(44_100, 2).use { eq ->
            assertFalse(eq.isReady)
            assertEquals(0, eq.process(buffer, buffer, 64))
            assertFalse(eq.setGains31(FloatArray(0)))
        }
        NativeVinyl(44_100, 2).use { vinyl ->
            assertFalse(vinyl.isReady)
            assertEquals(0, vinyl.process(buffer, buffer, 32))
        }
        NativeLosslessProbe(44_100, 2).use { probe ->
            assertFalse(probe.isReady)
            assertFalse(probe.feed(buffer, 64))
            assertEquals(0, probe.drain(0))
            assertEquals(0, probe.drain(-5))
        }
        NativeAudioSession(44_100, 2).use { session ->
            assertFalse(session.isReady)
            assertFalse(session.feedBlock(buffer, 0, 64, buffer, 0, 1f, false))
            assertEquals(0, session.analyze(FloatArray(32)))
        }
    }

    @Test
    fun hiresValidParams() {
        assertTrue(NativeHires.validParams(44_100, 2, 96_000))
        assertFalse(NativeHires.validParams(44_100, 2, 44_100))
        assertFalse(NativeHires.validParams(100, 2, 96_000))
        assertFalse(NativeHires.validParams(44_100, 3, 96_000))
        assertFalse(NativeHires.validParams(44_100, 2, 999_999))
    }

    // ---- 歌词解码 ----

    @Test
    fun decodeLrc_separatorInTextIsPreserved() {
        val result = LyricBridge.decodeLrcEntries(
            arrayOf("1000\u0001第一句\u0001含分隔符", "500\u0001第二句"),
        )
        val success = result as LyricBridge.LyricParseResult.Success
        assertEquals(2, success.entries.size)
        assertEquals("第一句\u0001含分隔符", success.entries[0].second)
        assertFalse(success.possiblyTruncated)
    }

    @Test
    fun decodeLrc_truncationSentinelAndCap() {
        val sentinel = LyricBridge.decodeLrcEntries(
            arrayOf("1000\u0001一句", "\u0001TRUNCATED"),
        ) as LyricBridge.LyricParseResult.Success
        assertTrue(sentinel.possiblyTruncated)
        assertEquals(1, sentinel.entries.size)

        val atCap = LyricBridge.decodeLrcEntries(
            Array(LyricBridge.MAX_LRC_LINES) { "$it\u0001行$it" },
        ) as LyricBridge.LyricParseResult.Success
        assertTrue("达到上限应提示可能截断", atCap.possiblyTruncated)
    }

    @Test
    fun decodeLrc_emptyVsMalformed() {
        assertTrue(
            LyricBridge.decodeLrcEntries(emptyArray()) is LyricBridge.LyricParseResult.Empty,
        )
        assertTrue(
            LyricBridge.decodeLrcEntries(arrayOf("没有分隔符", "abc\u0001坏时间"))
                is LyricBridge.LyricParseResult.Failure,
        )
    }

    @Test
    fun decodeYrc_separatorInLineAndWordText() {
        val result = LyricBridge.decodeYrcEntries(
            arrayOf("1000\u0001行\u0001文本\u00011000\u0001500\u0001字\u0001块"),
        )
        val success = result as LyricBridge.LyricParseResult.Success
        val word = success.entries.single()
        assertEquals("行\u0001文本", word.lineText)
        assertEquals(1000L, word.wordStartMs)
        assertEquals(500L, word.wordDurationMs)
        assertEquals("字\u0001块", word.wordText)
    }

    @Test
    fun lyricBridge_blankIsEmptyUnavailableIsFailure() {
        assertTrue(
            LyricBridge.parseResult(null) is LyricBridge.LyricParseResult.Empty,
        )
        assertTrue(
            LyricBridge.parseResult("   ") is LyricBridge.LyricParseResult.Empty,
        )
        if (!LyricBridge.isAvailable) {
            assertTrue(
                LyricBridge.parseResult("[00:01.00]一句")
                    is LyricBridge.LyricParseResult.Failure,
            )
        }
        val tooLong = "x".repeat(LyricBridge.MAX_RAW_CHARS + 1)
        assertTrue(
            LyricBridge.parseResult(tooLong) is LyricBridge.LyricParseResult.Failure,
        )
    }

    // ---- YRC 分组 ----

    private fun word(
        lineStart: Long,
        lineText: String,
        wordStart: Long,
        text: String,
    ) = LyricBridge.RawYrcWord(lineStart, lineText, wordStart, 500L, text)

    @Test
    fun groupYrc_sameTimeSameTextRepeatedLinesAreNotMerged() {
        val lyric = NativeLyricParser.groupYrcWords(
            listOf(
                word(1000, "副歌", 1000, "副"),
                word(1000, "副歌", 1500, "歌"),
                // 同时间同文本的第二遍：字块时间从头开始，必须断成新行
                word(1000, "副歌", 1000, "副"),
                word(1000, "副歌", 1500, "歌"),
                word(5000, "下一句", 5000, "下"),
            ),
        )
        assertEquals(3, lyric.lines.size)
        assertEquals(2, lyric.lines[0].words.size)
        assertEquals(2, lyric.lines[1].words.size)
        assertEquals("下一句", lyric.lines[2].text)
    }

    @Test
    fun groupYrc_nonConsecutiveSameKeyNotMergedAndSorted() {
        val lyric = NativeLyricParser.groupYrcWords(
            listOf(
                word(5000, "B", 5000, "b"),
                word(1000, "A", 1000, "a"),
                word(5000, "B", 5500, "b2"),
            ),
        )
        assertEquals(3, lyric.lines.size)
        assertEquals(listOf(1000L, 5000L, 5000L), lyric.lines.map { it.timeMs })
        // 稳定排序：两个 5000 的行保持出现顺序，各自只有一个字
        assertEquals("b", lyric.lines[1].words.single().text)
        assertEquals("b2", lyric.lines[2].words.single().text)
    }

    // ---- LosslessReport ----

    @Test
    fun losslessFromSlots_clampsOverflowAndNaN() {
        val report = LosslessReport.fromSlots(
            doubleArrayOf(
                Double.NaN, Double.POSITIVE_INFINITY, 2.0, 99.0,
                1e20, -5.0, 250.0, 7.0,
            ),
        )!!
        assertEquals(0.0, report.cutoffHz, 0.001)
        assertEquals(1.0, report.confidence, 0.001)
        assertEquals(LosslessReport.VERDICT_SOFT, report.verdict)
        assertEquals(Int.MAX_VALUE, report.frames)
        assertEquals(0.0, report.seconds, 0.001)
        assertEquals(100, report.score)
        assertEquals(1, report.hardEdge)
    }

    @Test
    fun losslessFormatting_usesDotDecimal() {
        val report = LosslessReport(
            cutoffHz = 19_500.0,
            dropDb = 70.0,
            confidence = 0.9,
            verdict = LosslessReport.VERDICT_TRUE,
            score = 90,
            hardEdge = 1,
            frames = 100,
            seconds = 12.5,
        )
        assertTrue(report.short.contains("19.5k"))
        assertTrue(report.label.contains("19.5k"))
    }
}
