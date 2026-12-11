package com.yieyu.core.domain.util

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomCorrectionTest {

    private val spec = RoomCorrection.SweepSpec()

    @Test
    fun sweep_structureAndLevel() {
        val signal = RoomCorrection.generateMeasurementSignal(spec)
        assertEquals(spec.totalFrames, signal.size)
        // 前段静音（测噪声底）与尾巴静音
        assertTrue(signal.take(spec.preSilenceFrames).all { it == 0f })
        assertTrue(signal.takeLast(spec.tailFrames).all { it == 0f })
        // 扫频段峰值 = 设定电平（留余量防削波），不超
        val peak = signal.maxOf { abs(it) }
        assertEquals(RoomCorrection.SWEEP_AMPLITUDE, peak, 0.01f)
    }

    @Test
    fun analyze_flatSystem_correctionNearZero() {
        // 平坦系统：延迟 80ms + 增益 -6dB，校正应接近全 0
        val reference = RoomCorrection.generateMeasurementSignal(spec)
        val delay = spec.sampleRate * 80 / 1000
        val recorded = FloatArray(reference.size + delay)
        for (i in reference.indices) {
            recorded[delay + i] = reference[i] * 0.5f
        }
        val result = RoomCorrection.analyze(recorded, spec)
        assertTrue(result is RoomCorrection.AnalysisResult.Success)
        val success = result as RoomCorrection.AnalysisResult.Success
        assertEquals(31, success.correctionDb.size)
        // 中频段（100Hz..4kHz）校正接近 0
        for (index in success.correctionDb.indices) {
            val freq = RoomCorrection.BAND_FREQUENCIES_HZ[index]
            if (freq in 100f..4000f) {
                assertTrue(
                    "band $freq correction ${success.correctionDb[index]}",
                    abs(success.correctionDb[index]) < 0.5f,
                )
            }
        }
    }

    @Test
    fun analyze_roomPeakAndDip_correctionInverts() {
        // 模拟房间：125Hz +8dB 峰（房间模式）、1kHz -6dB 谷
        val reference = RoomCorrection.generateMeasurementSignal(spec)
        var filtered = biquadPeak(reference, 125f, 8f, 1.2f)
        filtered = biquadPeak(filtered, 1000f, -6f, 1.0f)
        val delay = spec.sampleRate * 80 / 1000
        val recorded = FloatArray(filtered.size + delay)
        for (i in filtered.indices) {
            recorded[delay + i] = filtered[i] * 0.4f
        }
        val result = RoomCorrection.analyze(recorded, spec)
        assertTrue(result is RoomCorrection.AnalysisResult.Success)
        val correction =
            (result as RoomCorrection.AnalysisResult.Success).correctionDb
        val at125 = correction[
            RoomCorrection.BAND_FREQUENCIES_HZ.indexOf(125f)
        ]
        val at1000 = correction[
            RoomCorrection.BAND_FREQUENCIES_HZ.indexOf(1000f)
        ]
        // 峰处校正为负（压峰）、谷处为正（填谷），幅度被平滑/限幅收敛
        assertTrue("125Hz correction $at125", at125 < -4f)
        assertTrue("1kHz correction $at1000", at1000 > 3f)
        assertTrue(correction.all {
            it in RoomCorrection.MAX_CUT_DB..RoomCorrection.MAX_BOOST_DB
        })
    }

    @Test
    fun analyze_invalidMeasurements_failHonestly() {
        val reference = RoomCorrection.generateMeasurementSignal(spec)

        // 太短
        val short = RoomCorrection.analyze(
            reference.copyOf(spec.sampleRate), spec,
        )
        assertTrue(short is RoomCorrection.AnalysisResult.Failure)
        assertEquals(
            RoomCorrection.FailureReason.TOO_SHORT,
            (short as RoomCorrection.AnalysisResult.Failure).reason,
        )

        // 削波：扫频放大到顶格
        val clipped = FloatArray(reference.size) {
            (reference[it] * 8f).coerceIn(-1f, 1f)
        }
        val clippedResult = RoomCorrection.analyze(clipped, spec)
        assertTrue(clippedResult is RoomCorrection.AnalysisResult.Failure)
        assertEquals(
            RoomCorrection.FailureReason.CLIPPED,
            (clippedResult as RoomCorrection.AnalysisResult.Failure).reason,
        )

        // 太安静：全静音
        val silent = RoomCorrection.analyze(FloatArray(spec.totalFrames), spec)
        assertTrue(silent is RoomCorrection.AnalysisResult.Failure)
        assertEquals(
            RoomCorrection.FailureReason.TOO_QUIET,
            (silent as RoomCorrection.AnalysisResult.Failure).reason,
        )

        // 信噪比差：噪声底与扫频同量级
        var state = 123456789L
        fun noise(): Float {
            state = state xor (state shl 13)
            state = state xor (state ushr 7)
            state = state xor (state shl 17)
            return ((state ushr 40) and 0xFFFFFF).toFloat() / 8388608f - 1f
        }
        val noisy = FloatArray(reference.size) {
            reference[it] * 0.5f + noise() * 0.08f
        }
        val noisyResult = RoomCorrection.analyze(noisy, spec)
        assertTrue(noisyResult is RoomCorrection.AnalysisResult.Failure)
        assertEquals(
            RoomCorrection.FailureReason.LOW_SNR,
            (noisyResult as RoomCorrection.AnalysisResult.Failure).reason,
        )
    }

    @Test
    fun correctionFromResponse_limitsAndExtremes() {
        // 极端频响：低频 +30、高频 -30，校正仍被限幅且极端段权重衰减
        val response = List(31) { index ->
            when {
                index < 8 -> 30f
                index > 24 -> -30f
                else -> 0f
            }
        }
        val correction = RoomCorrection.correctionFromResponse(response)
        assertTrue(correction.all {
            it in RoomCorrection.MAX_CUT_DB..RoomCorrection.MAX_BOOST_DB
        })
        // 20Hz 权重为 0：不校正测不准的极端低频
        assertEquals(0f, correction[0], 0.001f)
        // 坏输入回平坦，不编造
        assertTrue(
            RoomCorrection.correctionFromResponse(listOf(1f, 2f))
                .all { it == 0f },
        )
        assertTrue(
            RoomCorrection.correctionFromResponse(
                List(31) { Float.NaN },
            ).all { it == 0f },
        )
    }

    /** RBJ 峰值滤波（模拟房间频响） */
    private fun biquadPeak(
        input: FloatArray,
        freqHz: Float,
        gainDb: Float,
        q: Float,
    ): FloatArray {
        val rate = spec.sampleRate.toDouble()
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * PI * freqHz / rate
        val alpha = sin(w) / (2.0 * q)
        var b0 = 1.0 + alpha * a
        var b1 = -2.0 * cos(w)
        var b2 = 1.0 - alpha * a
        val a0 = 1.0 + alpha / a
        var a1 = -2.0 * cos(w)
        var a2 = 1.0 - alpha / a
        b0 /= a0; b1 /= a0; b2 /= a0; a1 /= a0; a2 /= a0
        val out = FloatArray(input.size)
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        for (i in input.indices) {
            val x = input[i].toDouble()
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            out[i] = y.toFloat()
        }
        return out
    }
}
