package com.yieyu.core.domain.util

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IrLibraryTest {

    @Test
    fun synthVenues_distinctAndWithinContract() {
        val ids = IrLibrary.SYNTH_VENUES.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (venue in IrLibrary.SYNTH_VENUES) {
            assertTrue(venue.rt60Seconds in 0.3f..3.8f)
            assertTrue(venue.dry in 0f..2f)
            assertTrue(venue.wetGain in 0f..2.4f)
            assertTrue(venue.dampingEndHz < venue.dampingStartHz)
        }
    }

    @Test
    fun generateStereo_deterministicDecayingAndStereo() {
        val venue = IrLibrary.venue("concert")!!
        val first = IrLibrary.generateStereo(venue)
        val second = IrLibrary.generateStereo(venue)
        assertTrue(first.contentEquals(second))

        val frames = first.size / 2
        val duration = frames.toFloat() / IrLibrary.SYNTH_SAMPLE_RATE
        assertTrue("duration $duration", duration <= 3.9f)
        assertTrue(duration >= venue.rt60Seconds)

        // 峰值归一化到目标附近，不超
        val peak = first.maxOf { abs(it) }
        assertTrue(peak <= IrLibrary.TARGET_PEAK + 0.001f)
        assertTrue(peak > 0.8f)

        // 衰减：尾部 RMS 远低于头部（RT60 包络）
        fun rms(fromFrame: Int, untilFrame: Int): Float {
            var sum = 0.0
            for (frame in fromFrame until untilFrame) {
                val l = first[frame * 2].toDouble()
                val r = first[frame * 2 + 1].toDouble()
                sum += l * l + r * r
            }
            return sqrt(sum / ((untilFrame - fromFrame) * 2)).toFloat()
        }
        val headRms = rms(frames / 10, frames / 5)
        val tailRms = rms(frames * 9 / 10, frames)
        assertTrue("head $headRms tail $tailRms", tailRms < headRms * 0.2f)

        // 左右声道去相关（不是双单声道复制）
        var identical = 0
        for (frame in 0 until frames) {
            if (first[frame * 2] == first[frame * 2 + 1]) identical++
        }
        assertTrue(identical < frames / 10)
    }

    @Test
    fun generateStereo_longerRt60DecaysSlower() {
        fun tailRatio(id: String): Float {
            val ir = IrLibrary.generateStereo(IrLibrary.venue(id)!!)
            val frames = ir.size / 2
            fun rms(from: Int, until: Int): Float {
                var sum = 0.0
                for (frame in from until until) {
                    sum += ir[frame * 2].toDouble() * ir[frame * 2]
                }
                return sqrt(sum / (until - from)).toFloat()
            }
            // 同一绝对时刻（0.5s 处）相对头部的衰减
            val rate = IrLibrary.SYNTH_SAMPLE_RATE
            return rms(rate / 2, rate / 2 + rate / 10) /
                rms(rate / 20, rate / 20 + rate / 10)
        }
        // 教堂 RT60 3.6s 在 0.5s 处衰减远小于录音棚 0.7s
        assertTrue(tailRatio("cathedral") > tailRatio("studio") * 1.5f)
    }

    @Test
    fun synthWavBytes_importableRoundTrip() {
        // 合成 IR 的 WAV 必须能通过导入校验（同一条装载路径）
        for (venue in IrLibrary.SYNTH_VENUES) {
            val wav = IrLibrary.synthWavBytes(venue)
            val result = IrLibrary.parseAndNormalize(wav)
            assertTrue(
                "${venue.id}: $result",
                result is IrLibrary.ImportResult.Success,
            )
            val info = (result as IrLibrary.ImportResult.Success).info
            assertEquals(2, info.channels)
            assertEquals(IrLibrary.SYNTH_SAMPLE_RATE, info.sampleRate)
            assertTrue(info.durationSeconds <= IrLibrary.MAX_DURATION_SECONDS)
        }
    }

    @Test
    fun parseAndNormalize_normalizesPeak() {
        // 安静的 IR（峰值 -20dB）导入后归一化到 -1dBFS
        val rate = 44_100
        val frames = rate / 2
        val samples = FloatArray(frames * 2) { index ->
            val frame = index / 2
            (0.1f * exp(-frame.toFloat() / (rate * 0.1f)) *
                if (frame % 7 == 0) 1f else -0.5f)
        }
        val wav = IrLibrary.encodeWav16(samples, 2, rate)
        val result = IrLibrary.parseAndNormalize(wav)
        assertTrue(result is IrLibrary.ImportResult.Success)
        val success = result as IrLibrary.ImportResult.Success
        assertEquals(-20f, success.info.peakDbBefore, 1.5f)
        // 重编码后峰值接近目标
        val reparsed = IrLibrary.parseAndNormalize(success.wavBytes)
        assertTrue(reparsed is IrLibrary.ImportResult.Success)
        val peakDb = (reparsed as IrLibrary.ImportResult.Success)
            .info.peakDbBefore
        assertEquals(-1f, peakDb, 0.5f)
    }

    @Test
    fun parseAndNormalize_rejectsInvalid() {
        // 不是 WAV
        assertEquals(
            IrLibrary.ImportError.NOT_WAV,
            (IrLibrary.parseAndNormalize(ByteArray(100))
                as IrLibrary.ImportResult.Failure).error,
        )
        // 太长：5 秒
        val longWav = IrLibrary.encodeWav16(
            FloatArray(44_100 * 5 * 2) { 0.5f }, 2, 44_100,
        )
        assertEquals(
            IrLibrary.ImportError.TOO_LONG,
            (IrLibrary.parseAndNormalize(longWav)
                as IrLibrary.ImportResult.Failure).error,
        )
        // 近乎静音
        val silentWav = IrLibrary.encodeWav16(
            FloatArray(44_100) { 0.0001f }, 1, 44_100,
        )
        assertEquals(
            IrLibrary.ImportError.SILENT,
            (IrLibrary.parseAndNormalize(silentWav)
                as IrLibrary.ImportResult.Failure).error,
        )
        // 声道数不支持（3 声道，卷积矩阵只收 1/2/4）
        val threeChannel = IrLibrary.encodeWav16(
            FloatArray(44_100 * 3) { 0.5f }, 3, 44_100,
        )
        assertEquals(
            IrLibrary.ImportError.UNSUPPORTED_CHANNELS,
            (IrLibrary.parseAndNormalize(threeChannel)
                as IrLibrary.ImportResult.Failure).error,
        )
        // 太短
        val shortWav = IrLibrary.encodeWav16(
            FloatArray(1_000) { 0.5f }, 1, 44_100,
        )
        assertEquals(
            IrLibrary.ImportError.TOO_SHORT,
            (IrLibrary.parseAndNormalize(shortWav)
                as IrLibrary.ImportResult.Failure).error,
        )
    }
}
