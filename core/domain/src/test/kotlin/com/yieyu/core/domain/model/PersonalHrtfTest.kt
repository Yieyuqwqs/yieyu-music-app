package com.yieyu.core.domain.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class PersonalHrtfTest {

    @Test
    fun itd_growsMonotonicallyWithHeadCircumference() {
        val azimuth = (PI / 2).toFloat() // 正右
        val small = PersonalHrtfLogic.itdMs(
            PersonalHrtfProfile(headCircumferenceCm = 52f), azimuth,
        )
        val generic = PersonalHrtfLogic.itdMs(
            PersonalHrtfProfile.GENERIC, azimuth,
        )
        val large = PersonalHrtfLogic.itdMs(
            PersonalHrtfProfile(headCircumferenceCm = 62f), azimuth,
        )
        assertTrue(small < generic && generic < large)
        // 通用头围正侧方 ITD 应在真实量级 0.6–0.75ms
        assertTrue(generic in 0.6f..0.75f)
        // 正前/正后 ITD 为 0，左右镜像变号
        assertEquals(
            0f,
            PersonalHrtfLogic.itdMs(PersonalHrtfProfile.GENERIC, 0f),
            0.001f,
        )
        assertEquals(
            0f,
            PersonalHrtfLogic.itdMs(PersonalHrtfProfile.GENERIC, PI.toFloat()),
            0.001f,
        )
        assertEquals(
            -generic,
            PersonalHrtfLogic.itdMs(PersonalHrtfProfile.GENERIC, -azimuth),
            0.001f,
        )
    }

    @Test
    fun pinnaNotch_movesInverselyWithEarHeight() {
        val smallEar = PersonalHrtfLogic.pinnaNotchHz(
            PersonalHrtfProfile(earHeightMm = 56f),
        )
        val generic = PersonalHrtfLogic.pinnaNotchHz(PersonalHrtfProfile.GENERIC)
        val largeEar = PersonalHrtfLogic.pinnaNotchHz(
            PersonalHrtfProfile(earHeightMm = 74f),
        )
        assertTrue(smallEar > generic && generic > largeEar)
        assertEquals(6_500f, generic, 1f)
        // 反比关系：频率 × 耳高 = 常数
        assertEquals(smallEar * 56f, largeEar * 74f, 1f)
        // 耳越宽凹陷越深
        assertTrue(
            PersonalHrtfLogic.pinnaNotchDepthDb(
                PersonalHrtfProfile(earWidthMm = 40f),
            ) > PersonalHrtfLogic.pinnaNotchDepthDb(
                PersonalHrtfProfile(earWidthMm = 26f),
            ),
        )
    }

    @Test
    fun headShadow_farEarDarkensWithHeadSize() {
        val azimuth = (PI / 2).toFloat() // 声源正右，左耳是远耳
        val nearEar = PersonalHrtfLogic.headShadowAlpha(
            PersonalHrtfProfile.GENERIC, azimuth, earIsLeft = false, 44_100,
        )
        assertEquals(1f, nearEar, 0.001f)
        val farSmallHead = PersonalHrtfLogic.headShadowAlpha(
            PersonalHrtfProfile(headCircumferenceCm = 52f),
            azimuth, earIsLeft = true, 44_100,
        )
        val farLargeHead = PersonalHrtfLogic.headShadowAlpha(
            PersonalHrtfProfile(headCircumferenceCm = 62f),
            azimuth, earIsLeft = true, 44_100,
        )
        assertTrue(farLargeHead < farSmallHead && farSmallHead < 1f)
    }

    @Test
    fun dsp_disabledIsExactPassthrough() {
        val dsp = PersonalHrtfDsp(44_100)
        dsp.setConfig(
            enabled = false,
            profile = PersonalHrtfProfile(62f, 74f, 40f),
            azimuthRad = (PI / 2).toFloat(),
        )
        val samples = FloatArray(256) { sin(it * 0.3).toFloat() * 0.5f }
        val original = samples.copyOf()
        dsp.process(samples)
        assertArrayEquals(original, samples, 0f)
    }

    @Test
    fun dsp_enabledDelaysFarEarAndStaysFinite() {
        val sampleRate = 44_100
        val dsp = PersonalHrtfDsp(sampleRate)
        // 声源正右 + 大头：左耳应明显晚于右耳
        dsp.setConfig(
            enabled = true,
            profile = PersonalHrtfProfile(headCircumferenceCm = 62f),
            azimuthRad = (PI / 2).toFloat(),
        )
        // 先喂静音让平滑参数到位，再喂冲激看双耳到达时刻
        dsp.process(FloatArray(sampleRate / 5 * 2))
        val frames = 256
        val samples = FloatArray(frames * 2)
        samples[0] = 1f
        samples[1] = 1f
        dsp.process(samples)
        fun firstAbove(channel: Int): Int {
            for (frame in 0 until frames) {
                if (abs(samples[frame * 2 + channel]) > 0.05f) return frame
            }
            return -1
        }
        val rightArrival = firstAbove(1)
        val leftArrival = firstAbove(0)
        assertTrue(rightArrival in 0..4)
        // ITD 约 0.74ms ≈ 33 采样，留滤波爬升余量
        assertTrue(leftArrival - rightArrival in 15..60)
        assertTrue(samples.all { it.isFinite() && abs(it) <= 1.5f })
    }

    @Test
    fun dsp_notchAttenuatesAtPinnaFrequency() {
        val sampleRate = 48_000
        fun rmsAt(profile: PersonalHrtfProfile, freqHz: Float): Float {
            val dsp = PersonalHrtfDsp(sampleRate)
            dsp.setConfig(enabled = true, profile = profile, azimuthRad = 0f)
            val frames = sampleRate / 2
            val samples = FloatArray(frames * 2)
            for (frame in 0 until frames) {
                val v = sin(2.0 * PI * freqHz * frame / sampleRate).toFloat() * 0.5f
                samples[frame * 2] = v
                samples[frame * 2 + 1] = v
            }
            dsp.process(samples)
            // 取后半段（系数已收敛）算左耳 RMS
            var sum = 0.0
            var count = 0
            for (frame in frames / 2 until frames) {
                sum += samples[frame * 2] * samples[frame * 2]
                count++
            }
            return kotlin.math.sqrt(sum / count).toFloat()
        }
        // 通用档案凹陷在 6.5kHz：该频点应明显弱于 1kHz
        val atNotch = rmsAt(PersonalHrtfProfile.GENERIC, 6_500f)
        val atReference = rmsAt(PersonalHrtfProfile.GENERIC, 1_000f)
        assertTrue(atNotch < atReference * 0.75f)
        // 大耳凹陷下移到约 5.7kHz：在 6.5kHz 处的衰减应浅于通用档案
        val largeEarAt65 = rmsAt(PersonalHrtfProfile(earHeightMm = 74f), 6_500f)
        assertTrue(largeEarAt65 > atNotch)
    }

    @Test
    fun profile_normalizesOutOfRangeAndNaN() {
        val dirty = PersonalHrtfProfile(999f, Float.NaN, -5f).normalized()
        assertEquals(
            PersonalHrtfProfile.MAX_HEAD_CIRCUMFERENCE_CM,
            dirty.headCircumferenceCm, 0.001f,
        )
        assertEquals(
            PersonalHrtfProfile.GENERIC_EAR_HEIGHT_MM,
            dirty.earHeightMm, 0.001f,
        )
        assertEquals(
            PersonalHrtfProfile.MIN_EAR_WIDTH_MM,
            dirty.earWidthMm, 0.001f,
        )
        assertTrue(PersonalHrtfProfile.GENERIC.isGeneric)
    }
}
