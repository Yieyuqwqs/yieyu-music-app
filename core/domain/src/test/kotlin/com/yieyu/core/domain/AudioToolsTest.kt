package com.yieyu.core.domain

import com.yieyu.core.domain.util.AudioFileNames
import com.yieyu.core.domain.util.ClipPlanner
import com.yieyu.core.domain.util.LinearResampler
import com.yieyu.core.domain.util.TranscodePlanner
import com.yieyu.core.domain.util.TranscodeTarget
import com.yieyu.core.domain.util.floatToPcm16
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioToolsTest {

    // ------------------------------------------------------------ 剪辑规划

    @Test
    fun clipPlan_clampsToDurationAndMaxLength() {
        val plan = ClipPlanner.plan(
            startMs = 10_000L,
            endMs = 999_000L,
            fadeInMs = 0L,
            fadeOutMs = 0L,
            durationMs = 200_000L,
        )!!
        assertEquals(10_000L + ClipPlanner.MAX_CLIP_MS, plan.endMs)

        val toEnd = ClipPlanner.plan(
            startMs = 190_000L,
            endMs = 999_000L,
            fadeInMs = 0L,
            fadeOutMs = 0L,
            durationMs = 200_000L,
        )!!
        assertEquals(200_000L, toEnd.endMs)
    }

    @Test
    fun clipPlan_tooShortOrInverted_isNull() {
        assertNull(
            ClipPlanner.plan(0L, ClipPlanner.MIN_CLIP_MS - 1, 0L, 0L, 200_000L),
        )
        assertNull(ClipPlanner.plan(5_000L, 5_000L, 0L, 0L, 200_000L))
        assertNull(ClipPlanner.plan(6_000L, 5_000L, 0L, 0L, 200_000L))
    }

    @Test
    fun clipPlan_fadesShrinkToFitClip() {
        val clipMs = ClipPlanner.MIN_CLIP_MS
        val plan = ClipPlanner.plan(
            startMs = 0L,
            endMs = clipMs,
            fadeInMs = ClipPlanner.MAX_FADE_MS,
            fadeOutMs = ClipPlanner.MAX_FADE_MS,
            durationMs = 200_000L,
        )!!
        assertEquals(clipMs, plan.fadeInMs + plan.fadeOutMs)
        assertTrue(plan.fadeInMs in 0..clipMs)
    }

    @Test
    fun gainAt_fadeInStartsAtZero_fadeOutEndsAtZero_middleIsOne() {
        val sampleRate = 48_000
        val fadeMs = 1_000L
        val totalFrames = ClipPlanner.msToFrames(10_000L, sampleRate)
        assertEquals(
            0f,
            ClipPlanner.gainAt(0L, totalFrames, sampleRate, fadeMs, fadeMs),
            0.0001f,
        )
        assertEquals(
            1f,
            ClipPlanner.gainAt(totalFrames / 2, totalFrames, sampleRate, fadeMs, fadeMs),
            0.0001f,
        )
        // 最后一帧：淡出剩余 1 帧，增益接近 0 但不为负
        val lastGain = ClipPlanner.gainAt(
            totalFrames - 1, totalFrames, sampleRate, fadeMs, fadeMs,
        )
        assertTrue(lastGain in 0f..0.01f)
        // 无淡入淡出恒为 1
        assertEquals(
            1f,
            ClipPlanner.gainAt(0L, totalFrames, sampleRate, 0L, 0L),
            0.0001f,
        )
    }

    @Test
    fun gainAt_unknownTotalFrames_onlyFadesIn() {
        val sampleRate = 44_100
        assertEquals(
            1f,
            ClipPlanner.gainAt(1_000_000L, 0L, sampleRate, 0L, 5_000L),
            0.0001f,
        )
    }

    // ------------------------------------------------------------ 转码规格

    @Test
    fun outputSpec_aacResamplesHiRes_wavKeepsRate() {
        val aac = TranscodePlanner.outputSpec(TranscodeTarget.M4A_AAC, 192_000, 2)!!
        assertEquals(TranscodePlanner.AAC_MAX_SAMPLE_RATE, aac.sampleRate)
        assertTrue(aac.resample)

        val wav = TranscodePlanner.outputSpec(TranscodeTarget.WAV_PCM16, 192_000, 2)!!
        assertEquals(192_000, wav.sampleRate)
        assertFalse(wav.resample)
    }

    @Test
    fun outputSpec_multiChannelDropsToStereo_invalidIsNull() {
        val spec = TranscodePlanner.outputSpec(TranscodeTarget.M4A_AAC, 48_000, 6)!!
        assertEquals(TranscodePlanner.MAX_OUTPUT_CHANNELS, spec.channels)
        assertTrue(spec.droppedChannels)
        assertNull(TranscodePlanner.outputSpec(TranscodeTarget.M4A_AAC, 0, 2))
        assertNull(TranscodePlanner.outputSpec(TranscodeTarget.M4A_AAC, 48_000, 0))
    }

    @Test
    fun clampAacBitrate_snapsToSupported() {
        assertEquals(
            TranscodePlanner.AAC_BITRATES.first(),
            TranscodePlanner.clampAacBitrate(1),
        )
        assertEquals(
            TranscodePlanner.AAC_BITRATES.last(),
            TranscodePlanner.clampAacBitrate(Int.MAX_VALUE),
        )
        val mid = TranscodePlanner.AAC_BITRATES[1]
        assertEquals(mid, TranscodePlanner.clampAacBitrate(mid + 1))
    }

    @Test
    fun wavHeader_fieldsAndSizeLimit() {
        val sampleRate = 44_100
        val channels = 2
        val dataBytes = sampleRate * channels * 2L // 1 秒
        val header = TranscodePlanner.wavHeader(sampleRate, channels, dataBytes)
        assertEquals(TranscodePlanner.WAV_HEADER_BYTES, header.size)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))
        fun u32le(offset: Int): Long {
            var value = 0L
            for (i in 0..3) {
                value = value or ((header[offset + i].toLong() and 0xFF) shl (8 * i))
            }
            return value
        }
        assertEquals(36L + dataBytes, u32le(4))
        assertEquals(sampleRate.toLong(), u32le(24))
        assertEquals(dataBytes, u32le(40))
        assertFalse(TranscodePlanner.wavDataFits(Long.MAX_VALUE))
        assertTrue(TranscodePlanner.wavDataFits(0L))
    }

    @Test
    fun estimateBytes_unknownDurationIsNull() {
        assertNull(
            TranscodePlanner.estimateBytes(TranscodeTarget.M4A_AAC, 0L, 192_000, 48_000, 2),
        )
        val oneMinute = TranscodePlanner.estimateBytes(
            TranscodeTarget.M4A_AAC, 60_000L, 192_000, 48_000, 2,
        )!!
        assertEquals(60_000L * 192_000 / 8000L, oneMinute)
    }

    // ------------------------------------------------------------ 重采样

    @Test
    fun resampler_identityReturnsSameArray() {
        val resampler = LinearResampler(48_000, 48_000, 2)
        val input = floatArrayOf(0.1f, -0.1f, 0.2f, -0.2f)
        assertTrue(resampler.process(input, 2) === input)
    }

    @Test
    fun resampler_downsampleHalf_keepsConstantSignal() {
        val resampler = LinearResampler(96_000, 48_000, 1)
        val frames = 960
        val input = FloatArray(frames) { 0.5f }
        val output = resampler.process(input, frames)
        // 输出帧数约为一半（允许尾帧插值差一帧）
        assertTrue(output.size in (frames / 2 - 1)..(frames / 2 + 1))
        assertTrue(output.all { it == 0.5f })
    }

    @Test
    fun resampler_streamingChunksMatchOneShot() {
        val frames = 480
        val input = FloatArray(frames) { (it % 48) / 48f }
        val oneShot = LinearResampler(96_000, 48_000, 1).process(input, frames)

        val streaming = LinearResampler(96_000, 48_000, 1)
        val first = streaming.process(input.copyOfRange(0, frames / 2), frames / 2)
        val second = streaming.process(input.copyOfRange(frames / 2, frames), frames / 2)
        assertArrayEquals(oneShot, first + second, 0.0001f)
    }

    // ------------------------------------------------------------ 杂项

    @Test
    fun floatToPcm16_clamps() {
        assertEquals(32767.toShort(), floatToPcm16(2f))
        assertEquals((-32767).toShort(), floatToPcm16(-2f))
        assertEquals(0.toShort(), floatToPcm16(0f))
    }

    @Test
    fun fileNames_sanitizeAndStrip() {
        assertEquals(
            "a b c.m4a",
            AudioFileNames.sanitize("a/b:c", "m4a"),
        )
        assertEquals(
            "audio.wav",
            AudioFileNames.sanitize("///", "wav"),
        )
        assertEquals("song", AudioFileNames.stripExtension("song.flac"))
        assertEquals("noext", AudioFileNames.stripExtension("noext"))
    }
}
